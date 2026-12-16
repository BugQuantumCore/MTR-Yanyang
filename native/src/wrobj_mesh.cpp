// SPDX-License-Identifier: MIT
//
// wrobj_mesh.cpp — the RawMesh/RawModel algorithms that dominate CPU time in
// MTR's vehicle model pipeline.
//
// Each function is a transliteration of one method in
// org.mtr.mapping.render.model.RawMesh / RawModel. The Java versions are a mix
// of boxing (Vector3f per vertex per transform), HashMap<Vertex,Integer> keyed
// on four boxed values, and several full vertex-list copies per call. Moving
// them here removes the allocation traffic; the arithmetic is deliberately kept
// in the same association order so the bytes written to the GPU are unchanged.

#include "wrobj/wrobj_model.hpp"

#include <algorithm>
#include <cmath>
#include <utility>
#include <vector>

namespace wrobj {
namespace {

/// Java Face.flip() — ArrayUtils.reverse over the ordered index list.
void flip(Face& face) {
    std::reverse(face.vertices.begin(), face.vertices.end());
}

/// Everything in rotateAxis() that depends only on the angle and the axis,
/// evaluated once per mesh instead of once per vector. Internal to this file:
/// nothing outside RawMesh::applyRotationAxis and RawMesh::appendPlaced rotates
/// in bulk.
///
/// RawMesh::applyRotationAxis used to call rotateAxis for every position and
/// every normal of every vertex, and each call evaluates std::sin (plus the
/// quadrant arithmetic of cosFromSin, or the double-precision cos/sin of the
/// Rodrigues path) — the same value every time, because the angle and the axis
/// are loop-invariant. Hoisting them removes two transcendental evaluations and
/// the cardinal-axis tests per vertex. The per-vector arithmetic below is
/// spelled with exactly rotateAxis's expressions and association order, so
/// every rotated component keeps the bits the per-vector form produced (which is
/// what the rotated-quad golden case pins).
struct AxisRotation {
    enum class Path : uint8_t { X, Y, Z, General };
    Path path;
    /// Cardinal path: sin/cos of (axis component × angle), as jomlRotateX/Y/Z
    /// compute them (sin first, then cosFromSin of that same sin).
    float sin;
    float cos;
    /// General (Rodrigues) path: the nine JOML Matrix4f.rotateAxis products,
    /// each the same sub-expression rotateAxis forms per vector.
    double m[9];
};

AxisRotation makeAxisRotation(float angle, float axisX, float axisY, float axisZ) {
    AxisRotation r;
    r.sin = 0.0F;
    r.cos = 0.0F;
    // The cardinal fast paths, in JOML's order and with JOML's absEqualsOne test.
    if (axisY == 0.0F && axisZ == 0.0F && (axisX == 1.0F || axisX == -1.0F)) {
        r.path = AxisRotation::Path::X;
        const float a = axisX * angle;
        r.sin = std::sin(a);
        r.cos = jomlCosFromSin(r.sin, a);
        return r;
    }
    if (axisX == 0.0F && axisZ == 0.0F && (axisY == 1.0F || axisY == -1.0F)) {
        r.path = AxisRotation::Path::Y;
        const float a = axisY * angle;
        r.sin = std::sin(a);
        r.cos = jomlCosFromSin(r.sin, a);
        return r;
    }
    if (axisX == 0.0F && axisY == 0.0F && (axisZ == 1.0F || axisZ == -1.0F)) {
        r.path = AxisRotation::Path::Z;
        const float a = axisZ * angle;
        r.sin = std::sin(a);
        r.cos = jomlCosFromSin(r.sin, a);
        return r;
    }

    r.path = AxisRotation::Path::General;
    const float csF = static_cast<float>(std::cos(static_cast<double>(angle)));
    const float snF = static_cast<float>(std::sin(static_cast<double>(angle)));
    const double cs = static_cast<double>(csF);
    const double sn = static_cast<double>(snF);
    const double omc = 1.0 - cs;
    const double ax = static_cast<double>(axisX);
    const double ay = static_cast<double>(axisY);
    const double az = static_cast<double>(axisZ);
    r.m[0] = cs + ax * ax * omc;
    r.m[1] = ax * ay * omc - sn * az;
    r.m[2] = ax * az * omc + sn * ay;
    r.m[3] = ax * ay * omc + sn * az;
    r.m[4] = cs + ay * ay * omc;
    r.m[5] = ay * az * omc - sn * ax;
    r.m[6] = ax * az * omc - sn * ay;
    r.m[7] = ay * az * omc + sn * ax;
    r.m[8] = cs + az * az * omc;
    return r;
}

void applyAxisRotation(const AxisRotation& r, Vec3f& v) {
    switch (r.path) {
        case AxisRotation::Path::X: {
            const float y = v.y * r.cos - v.z * r.sin;
            const float z = v.y * r.sin + v.z * r.cos;
            v.y = y;
            v.z = z;
            return;
        }
        case AxisRotation::Path::Y: {
            const float x = v.x * r.cos + v.z * r.sin;
            const float z = -v.x * r.sin + v.z * r.cos;
            v.x = x;
            v.z = z;
            return;
        }
        case AxisRotation::Path::Z: {
            const float x = v.x * r.cos - v.y * r.sin;
            const float y = v.x * r.sin + v.y * r.cos;
            v.x = x;
            v.y = y;
            return;
        }
        case AxisRotation::Path::General: {
            const double x = static_cast<double>(v.x);
            const double y = static_cast<double>(v.y);
            const double z = static_cast<double>(v.z);
            v.x = static_cast<float>(x * r.m[0] + y * r.m[1] + z * r.m[2]);
            v.y = static_cast<float>(x * r.m[3] + y * r.m[4] + z * r.m[5]);
            v.z = static_cast<float>(x * r.m[6] + y * r.m[7] + z * r.m[8]);
            return;
        }
    }
}

/// JOML's 180-degree turn about Y, as RawMesh::applyRotationY(180.0F) builds
/// it: Math.toRadians applied in double, then the cardinal Y path of rotateAxis.
AxisRotation makeY180Rotation() {
    return makeAxisRotation(static_cast<float>(static_cast<double>(180.0F) * kDegreesToRadians), 0.0F, 1.0F, 0.0F);
}

/// Smallest power of two that is at least `value` (never below 16).
inline size_t roundUpPow2(size_t value) {
    size_t result = 16;
    while (result < value) {
        result *= 2;
    }
    return result;
}

/// A chained hash table whose buckets and chain links live in two flat arrays.
///
/// `heads` holds the element index at the head of each chain (-1 = empty) and
/// `next` is parallel to the caller's element vector, naming the element that
/// was in the same chain before it. Lookups therefore walk the chain exactly as
/// the unordered_map<uint64_t, vector<int32_t>> this replaces iterated its
/// bucket vector — but no element ever costs a node allocation plus a vector
/// allocation: the whole table is two arrays that grow geometrically.
///
/// The table stores element indexes only (the element is whatever the caller
/// keeps in a vector of the same length), plus each element's hash for rehashes.
/// After a rehash the chains keep insertion order, so a probe finds the same
/// first match as before. (It could not be otherwise: an element is only
/// appended when nothing equal was found, so at most one member of a chain ever
/// compares equal to a probe.)
class ChainTable {
public:
    /// `expectedCount` elements are expected; the table starts with headroom
    /// for twice that many and only grows when more arrive, and the per-element
    /// arrays are sized once for the same count.
    explicit ChainTable(size_t expectedCount)
            : heads_(roundUpPow2(expectedCount * 2), -1) {
        hashes_.reserve(expectedCount + 1);
        next_.reserve(expectedCount + 1);
    }

    /// Index of the first element of the chain for `hash` that `equals` accepts,
    /// or -1.
    template <typename Equals>
    int32_t find(uint64_t hash, const Equals& equals) const {
        int32_t element = heads_[hash & (heads_.size() - 1)];
        while (element >= 0) {
            if (equals(element)) {
                return element;
            }
            element = next_[static_cast<size_t>(element)];
        }
        return -1;
    }

    /// Link the next element (index == count()) into the chain for `hash`.
    void insert(uint64_t hash) {
        if (count_ >= heads_.size() - heads_.size() / 4) {
            rehash();
        }
        const size_t bucket = hash & (heads_.size() - 1);
        hashes_.push_back(hash);
        next_.push_back(heads_[bucket]);
        heads_[bucket] = static_cast<int32_t>(count_);
        count_++;
    }

private:
    void rehash() {
        std::vector<int32_t> heads(heads_.size() * 2, -1);
        const size_t mask = heads.size() - 1;
        // Re-linking from the newest element to the oldest leaves the oldest at
        // the head of each chain: insertion order, as before the rehash.
        for (int32_t i = static_cast<int32_t>(count_) - 1; i >= 0; i--) {
            const size_t bucket = hashes_[static_cast<size_t>(i)] & mask;
            next_[static_cast<size_t>(i)] = heads[bucket];
            heads[bucket] = i;
        }
        std::swap(heads_, heads);
    }

    std::vector<int32_t> heads_;
    std::vector<int32_t> next_;
    std::vector<uint64_t> hashes_;
    size_t count_ = 0;
};

} // namespace

// ---------------------------------------------------------------------------
// RawMesh
// ---------------------------------------------------------------------------

void RawMesh::clear() {
    vertices.clear();
    faces.clear();
}

void RawMesh::append(const RawMesh& next) {
    const int32_t vertexOffset = static_cast<int32_t>(vertices.size());
    vertices.insert(vertices.end(), next.vertices.begin(), next.vertices.end());
    faces.reserve(faces.size() + next.faces.size());
    for (const Face& source : next.faces) {
        Face shifted;
        shifted.vertices.reserve(source.vertices.size());
        for (const int32_t index : source.vertices) {
            shifted.vertices.push_back(index + vertexOffset);
        }
        faces.push_back(std::move(shifted));
    }
}

void RawMesh::append(RawMesh&& next) {
    const int32_t vertexOffset = static_cast<int32_t>(vertices.size());
    vertices.insert(vertices.end(), std::make_move_iterator(next.vertices.begin()),
            std::make_move_iterator(next.vertices.end()));
    // The source's Face objects hand over their index lists as they are: the
    // offset is applied in place, so no per-face list is rebuilt or copied.
    faces.reserve(faces.size() + next.faces.size());
    for (Face& source : next.faces) {
        for (int32_t& index : source.vertices) {
            index += vertexOffset;
        }
    }
    faces.insert(faces.end(), std::make_move_iterator(next.faces.begin()),
            std::make_move_iterator(next.faces.end()));
}

void RawMesh::appendPlaced(const RawMesh& next, float x, float y, float z, bool flipY180) {
    // RawMesh's copy constructor copies the vertex array as it is; the
    // translation and the optional rotation then run over the copy in two more
    // passes, and RawModel.append copies or moves the result once more. Here
    // the copy, the translation (add) and the rotation (applyAxisRotation, the
    // hoisted form of applyRotationY(180.0F)) run on each vertex in turn, in
    // that order, as it is written into this mesh: the same operations on the
    // same values, so the same bits, without the temporary mesh whose index
    // lists were allocated only to be moved.
    const int32_t vertexOffset = static_cast<int32_t>(vertices.size());
    vertices.reserve(vertices.size() + next.vertices.size());
    if (flipY180) {
        const AxisRotation rotation = makeY180Rotation();
        for (const Vertex& source : next.vertices) {
            vertices.push_back(source);
            Vertex& vertex = vertices.back();
            add(vertex.position, x, y, z);
            applyAxisRotation(rotation, vertex.position);
            applyAxisRotation(rotation, vertex.normal);
        }
    } else {
        for (const Vertex& source : next.vertices) {
            vertices.push_back(source);
            add(vertices.back().position, x, y, z);
        }
    }

    // Same index shift as append(const RawMesh&), each list built at its final
    // size.
    faces.reserve(faces.size() + next.faces.size());
    for (const Face& source : next.faces) {
        Face shifted;
        shifted.vertices.resize(source.vertices.size());
        for (size_t i = 0; i < source.vertices.size(); i++) {
            shifted.vertices[i] = source.vertices[i] + vertexOffset;
        }
        faces.push_back(std::move(shifted));
    }
}

void RawMesh::triangulate() {
    // Exact output size: every face with n >= 3 corners yields n - 2 triangles.
    size_t triangleCount = 0;
    for (const Face& face : faces) {
        if (face.vertices.size() >= 3) {
            triangleCount += face.vertices.size() - 2;
        }
    }
    std::vector<Face> newFaces;
    newFaces.reserve(triangleCount);
    for (const Face& face : faces) {
        const size_t count = face.vertices.size();
        // Java Face.triangulate() assumes at least three indices.
        if (count < 3) {
            continue;
        }
        for (size_t i = 2; i < count; i++) {
            Face triangle;
            triangle.vertices.push_back(face.vertices[0]);
            triangle.vertices.push_back(face.vertices[i - 1]);
            triangle.vertices.push_back(face.vertices[i]);
            newFaces.push_back(std::move(triangle));
        }
    }
    faces = std::move(newFaces);
}

void RawMesh::distinct() {
    std::vector<Vertex> distinctVertices;
    distinctVertices.reserve(vertices.size());

    // Element indexes of the vertex table are positions in distinctVertices, and
    // element indexes of the face table are positions in orderedFaceIndices;
    // both pairs grow in lockstep (one insert per push).
    ChainTable vertexTable(vertices.size());
    ChainTable faceTable(faces.size());
    std::vector<size_t> orderedFaceIndices;
    orderedFaceIndices.reserve(faces.size());

    const size_t faceCount = faces.size();
    for (size_t faceIndex = 0; faceIndex < faceCount; faceIndex++) {
        Face& face = faces[faceIndex];
        for (int32_t& vertexIndex : face.vertices) {
            const Vertex& vertex = vertices[static_cast<size_t>(vertexIndex)];
            const uint64_t hash = vertexHash(vertex);
            int32_t newIndex = vertexTable.find(hash, [&](int32_t candidate) {
                return vertexEquals(distinctVertices[static_cast<size_t>(candidate)], vertex);
            });
            if (newIndex < 0) {
                distinctVertices.push_back(vertex);
                newIndex = static_cast<int32_t>(distinctVertices.size()) - 1;
                vertexTable.insert(hash);
            }
            vertexIndex = newIndex;
        }

        // The Java implementation collects faces into a HashSet, where Face
        // equality is Arrays.equals over the index list. Faces are therefore
        // de-duplicated *after* their indices were rewritten above, which is why
        // both loops live in one pass here.
        uint64_t faceHash = 0xCBF29CE484222325ULL;
        for (const int32_t index : face.vertices) {
            faceHash ^= static_cast<uint64_t>(static_cast<uint32_t>(index));
            faceHash *= 0x100000001B3ULL;
        }
        const bool isDuplicate = faceTable.find(faceHash, [&](int32_t candidate) {
            return faces[orderedFaceIndices[static_cast<size_t>(candidate)]].vertices == face.vertices;
        }) >= 0;
        if (!isDuplicate) {
            orderedFaceIndices.push_back(faceIndex);
            faceTable.insert(faceHash);
        }
    }

    // The Java implementation puts the de-duplicated faces into a HashSet and then does
    // this.faces.addAll(distinctFaces), so the face order that survives is the set's iteration
    // order rather than the order the faces were added in. That order is decided by
    // HashMap bucket index and is therefore reproducible, it just is not insertion order.
    //
    // This matters because the index buffer is written from this list: getting it wrong keeps
    // every vertex and every triangle correct while permuting the faces, which is exactly the
    // symptom the equivalence harness reported on uv-seams (index 6 was 18 against 4, with
    // byte-identical vertex data). Vertex indices are unaffected, because Java assigns those
    // inside the forEach above, in input order, before the set is ever consulted.
    //
    // Java's HashSet<Face> here holds one element per distinct face. A HashSet is backed by a
    // HashMap whose table starts at 16 and doubles once size exceeds 0.75 * capacity. Bucket
    // index is (hash ^ (hash >>> 16)) & (capacity - 1), and entries within one bucket keep
    // insertion order, so ordering by bucket index is a stable sort of the insertion-ordered
    // list.
    //
    // The growth is simulated rather than solved for, because the closed form (smallest power
    // of two above 4/3 of the count) is off by one doubling at the boundary where a count equal
    // to 0.75 * capacity still fits the current table.
    //
    // The seed is NOT 16: the set is constructed with new HashSet<>(faces.size()), so the
    // first put allocates tableSizeFor(pre-dedup face count) buckets - the smallest power of
    // two at least that count - and only grows by doubling from there. A mesh whose original
    // face count is under 12 therefore iterates in a different order than a default-sized
    // set would, which the small golden fixtures pin.
    const size_t faceTotal = orderedFaceIndices.size();
    uint32_t seed = static_cast<uint32_t>(faceCount);
    if (seed > 0) {
        seed -= 1;
        seed |= seed >> 1;
        seed |= seed >> 2;
        seed |= seed >> 4;
        seed |= seed >> 8;
        seed |= seed >> 16;
        seed += 1;
    }
    uint32_t tableCapacity = seed == 0 ? 1 : seed;
    while (faceTotal > static_cast<size_t>(tableCapacity) * 3 / 4) {
        tableCapacity *= 2;
    }
    const uint32_t mask = tableCapacity - 1;

    // Arrays.hashCode(int[]): result = 1; for each element result = 31 * result + element,
    // with Java's 32-bit wraparound. This is Face.hashCode.
    const auto bucketOf = [mask](const Face& face) {
        int32_t result = 1;
        for (const int32_t index : face.vertices) {
            result = static_cast<int32_t>(static_cast<uint32_t>(result) * 31U
                    + static_cast<uint32_t>(index));
        }
        const uint32_t spread = static_cast<uint32_t>(result) ^ (static_cast<uint32_t>(result) >> 16);
        return spread & mask;
    };

    // Order by Java's bucket index, ties in insertion order. That is exactly a
    // stable sort on bucketOf(), done as a counting sort so the bucket of every
    // face is evaluated once instead of once per comparison: the bucket numbers
    // are dense integers in [0, tableCapacity), which is the case counting
    // sort exists for.
    std::vector<uint32_t> buckets(faceTotal);
    std::vector<size_t> bucketStart(tableCapacity + 1, 0);
    for (size_t i = 0; i < faceTotal; i++) {
        const uint32_t bucket = bucketOf(faces[orderedFaceIndices[i]]);
        buckets[i] = bucket;
        bucketStart[bucket + 1]++;
    }
    for (size_t b = 0; b < tableCapacity; b++) {
        bucketStart[b + 1] += bucketStart[b];
    }
    // Scatter each kept face into its bucket's run; walking the insertion order
    // and advancing a per-bucket cursor is what makes ties keep that order.
    std::vector<Face> distinctFaces(faceTotal);
    std::vector<size_t> cursor(bucketStart.begin(), bucketStart.end());
    for (size_t i = 0; i < faceTotal; i++) {
        distinctFaces[cursor[buckets[i]]++] = std::move(faces[orderedFaceIndices[i]]);
    }

    vertices = std::move(distinctVertices);
    faces = std::move(distinctFaces);
}

void RawMesh::generateNormals() {
    // Exact output size: one vertex per corner of every face with >= 3
    // corners. A triangle soup therefore grows threefold here, and reserving
    // the input size would have reallocated and copied it ~twice on the way.
    size_t cornerCount = 0;
    for (const Face& face : faces) {
        if (face.vertices.size() >= 3) {
            cornerCount += face.vertices.size();
        }
    }
    std::vector<Vertex> newVertices;
    newVertices.reserve(cornerCount);

    for (Face& face : faces) {
        if (face.vertices.size() < 3) {
            continue;
        }
        const int32_t i0 = face.vertices[0];
        const int32_t i1 = face.vertices[1];
        const int32_t i2 = face.vertices[2];
        const Vec3f& p0 = vertices[static_cast<size_t>(i0)].position;
        const Vec3f& p1 = vertices[static_cast<size_t>(i1)].position;
        const Vec3f& p2 = vertices[static_cast<size_t>(i2)].position;

        // The cross product itself is double precision, matching the Java method.
        // The edge subtraction is NOT: the Java lambda subtracts in FLOAT first and
        // widens the result (fsub, then f2d), so narrowing here would be widening
        // there. A double subtraction keeps bits the float one rounds away, and
        // those extra bits change whether the two triangles of one quad compute
        // bit-identical normals - which decides whether distinct() merges the
        // shared corners. The rotated-quad golden case pins exactly this.
        const double ax = static_cast<double>(p1.x - p0.x);
        const double ay = static_cast<double>(p1.y - p0.y);
        const double az = static_cast<double>(p1.z - p0.z);
        const double bx = static_cast<double>(p2.x - p0.x);
        const double by = static_cast<double>(p2.y - p0.y);
        const double bz = static_cast<double>(p2.z - p0.z);
        const double nx = ay * bz - az * by;
        const double ny = az * bx - ax * bz;
        const double nz = ax * by - ay * bx;
        const double lengthSquared = nx * nx + ny * ny + nz * nz;

        // A degenerate triangle leaves every normal unchanged. When a normal is
        // zero the Java code substitutes the face normal, or +Y for the
        // degenerate case.
        const bool degenerate = lengthSquared == 0.0;
        float mx = 0.0F;
        float my = 1.0F;
        float mz = 0.0F;
        if (!degenerate) {
            const double inverseLength = 1.0 / std::sqrt(lengthSquared);
            mx = static_cast<float>(nx * inverseLength);
            my = static_cast<float>(ny * inverseLength);
            mz = static_cast<float>(nz * inverseLength);
        }

        const Vec3f replacement(mx, my, mz);
        for (int32_t& vertexIndex : face.vertices) {
            // The corner is appended as a copy of the original vertex and the
            // normal is then substituted in place: one copy of the 32-byte
            // Vertex, instead of the temporary that was then pushed back (copied
            // once more) before.
            newVertices.emplace_back(vertices[static_cast<size_t>(vertexIndex)]);
            if (newVertices.back().normal.isZero()) {
                newVertices.back().normal = replacement;
            }
            vertexIndex = static_cast<int32_t>(newVertices.size()) - 1;
        }
    }

    vertices = std::move(newVertices);
}

void RawMesh::applyTranslation(float x, float y, float z) {
    for (Vertex& vertex : vertices) {
        add(vertex.position, x, y, z);
    }
}

void RawMesh::applyRotationAxis(float angle, const Vec3f& axis) {
    // The public API takes degrees; rotateAxis takes radians, exactly as JOML splits it:
    // RawMesh.applyRotation does Math.toRadians(angle) and then calls
    // Vector3f.rotateAxis with the result. Passing degrees straight through rotates by a
    // wildly wrong amount rather than failing, which is why the equivalence harness caught
    // this as a few millimetres of position drift and a completely wrong normal rather than
    // as an obvious error.
    const float radians = static_cast<float>(static_cast<double>(angle) * kDegreesToRadians);
    // The sin/cos work of rotateAxis depends only on the angle and the axis, so
    // it is evaluated once per mesh instead of twice per vertex; see
    // AxisRotation for why every rotated component keeps its bits.
    const AxisRotation rotation = makeAxisRotation(radians, axis.x, axis.y, axis.z);
    for (Vertex& vertex : vertices) {
        applyAxisRotation(rotation, vertex.position);
        applyAxisRotation(rotation, vertex.normal);
    }
}

void RawMesh::applyRotationX(float degrees) {
    applyRotationAxis(degrees, Vec3f(1.0F, 0.0F, 0.0F));
}

void RawMesh::applyRotationY(float degrees) {
    applyRotationAxis(degrees, Vec3f(0.0F, 1.0F, 0.0F));
}

void RawMesh::applyRotationZ(float degrees) {
    applyRotationAxis(degrees, Vec3f(0.0F, 0.0F, 1.0F));
}

void RawMesh::applyScale(float x, float y, float z) {
    const float rx = 1.0F / x;
    const float ry = 1.0F / y;
    const float rz = 1.0F / z;
    const float rx2 = rx * rx;
    const float ry2 = ry * ry;
    const float rz2 = rz * rz;
    const bool reverse = x * y * z < 0.0F;

    for (Vertex& vertex : vertices) {
        mul(vertex.position, x, y, z);
        const float nx2 = vertex.normal.x * vertex.normal.x;
        const float ny2 = vertex.normal.y * vertex.normal.y;
        const float nz2 = vertex.normal.z * vertex.normal.z;
        const float u1 = nx2 * rx2 + ny2 * ry2 + nz2 * rz2;
        if (u1 != 0.0F) {
            const float u2 = std::sqrt((nx2 + ny2 + nz2) / u1);
            mul(vertex.normal, rx * u2, ry * u2, rz * u2);
        }
    }

    if (reverse) {
        for (Face& face : faces) {
            flip(face);
        }
    }
}

void RawMesh::applyMirror(bool vx, bool vy, bool vz, bool nx, bool ny, bool nz) {
    const float sx = vx ? -1.0F : 1.0F;
    const float sy = vy ? -1.0F : 1.0F;
    const float sz = vz ? -1.0F : 1.0F;
    const float snx = nx ? -1.0F : 1.0F;
    const float sny = ny ? -1.0F : 1.0F;
    const float snz = nz ? -1.0F : 1.0F;
    for (Vertex& vertex : vertices) {
        mul(vertex.position, sx, sy, sz);
        mul(vertex.normal, snx, sny, snz);
    }

    int32_t numFlips = 0;
    if (vx) {
        numFlips++;
    }
    if (vy) {
        numFlips++;
    }
    if (vz) {
        numFlips++;
    }
    if (numFlips % 2 != 0) {
        for (Face& face : faces) {
            flip(face);
        }
    }
}

void RawMesh::applyUVMirror(bool u, bool v) {
    for (Vertex& vertex : vertices) {
        if (u) {
            vertex.u = 1.0F - vertex.u;
        }
        if (v) {
            vertex.v = 1.0F - vertex.v;
        }
    }
}

void RawMesh::applyShear(const Vec3f& dir, const Vec3f& shear, float ratio) {
    for (Vertex& vertex : vertices) {
        const float n1 = ratio * (dir.x * vertex.position.x + dir.y * vertex.position.y
                + dir.z * vertex.position.z);
        vertex.position.x += shear.x * n1;
        vertex.position.y += shear.y * n1;
        vertex.position.z += shear.z * n1;

        if (!vertex.normal.isZero()) {
            const float n2 = ratio * (shear.x * vertex.normal.x + shear.y * vertex.normal.y
                    + shear.z * vertex.normal.z);
            vertex.normal.x += (dir.x * -n2);
            vertex.normal.y += (dir.y * -n2);
            vertex.normal.z += (dir.z * -n2);
            normalize(vertex.normal);
        }
    }
}

// ---------------------------------------------------------------------------
// RawModel
// ---------------------------------------------------------------------------

RawMesh& RawModel::getOrCreate(const MaterialProps& material) {
    for (size_t i = 0; i < keys.size(); i++) {
        if (keys[i] == material) {
            return meshes[i];
        }
    }
    keys.push_back(material);
    meshes.emplace_back();
    meshes.back().material = material;
    return meshes.back();
}

void RawModel::append(const RawMesh& next) {
    RawMesh& target = getOrCreate(next.material);
    if (&target == &next) {
        return; // Java throws "Mesh self-appending"; the caller cannot hit this.
    }
    target.append(next);
}

void RawModel::append(RawMesh&& next) {
    RawMesh& target = getOrCreate(next.material);
    if (&target == &next) {
        return; // Java throws "Mesh self-appending"; the caller cannot hit this.
    }
    target.append(std::move(next));
}

void RawModel::appendPlaced(const RawMesh& next, const MaterialProps& material, float x, float y, float z, bool flipY180) {
    // The bucket is chosen by the placed mesh's MaterialProperties, exactly as
    // RawModel.append(next) would choose it from next.material.
    RawMesh& target = getOrCreate(material);
    if (&target == &next) {
        return; // Java throws "Mesh self-appending"; the caller cannot hit this.
    }
    target.appendPlaced(next, x, y, z, flipY180);
}

void RawModel::triangulate() {
    for (RawMesh& mesh : meshes) {
        mesh.triangulate();
    }
}

void RawModel::distinct() {
    for (RawMesh& mesh : meshes) {
        mesh.distinct();
    }
}

void RawModel::generateNormals() {
    for (RawMesh& mesh : meshes) {
        mesh.generateNormals();
    }
}

void RawModel::applyTranslation(float x, float y, float z) {
    for (RawMesh& mesh : meshes) {
        mesh.applyTranslation(x, y, z);
    }
}

void RawModel::applyRotationX(float degrees) {
    for (RawMesh& mesh : meshes) {
        mesh.applyRotationX(degrees);
    }
}

void RawModel::applyRotationY(float degrees) {
    for (RawMesh& mesh : meshes) {
        mesh.applyRotationY(degrees);
    }
}

void RawModel::applyRotationZ(float degrees) {
    for (RawMesh& mesh : meshes) {
        mesh.applyRotationZ(degrees);
    }
}

void RawModel::applyScale(float x, float y, float z) {
    for (RawMesh& mesh : meshes) {
        mesh.applyScale(x, y, z);
    }
}

void RawModel::applyMirror(bool vx, bool vy, bool vz, bool nx, bool ny, bool nz) {
    for (RawMesh& mesh : meshes) {
        mesh.applyMirror(vx, vy, vz, nx, ny, nz);
    }
}

void RawModel::applyUVMirror(bool u, bool v) {
    for (RawMesh& mesh : meshes) {
        mesh.applyUVMirror(u, v);
    }
}

} // namespace wrobj
