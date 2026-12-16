// SPDX-License-Identifier: MIT
//
// wrobj_parse.cpp — OBJ and MTL readers that reproduce de.javagl.obj exactly.
//
// ObjReader and MtlReader have several behaviours that are easy to get subtly
// wrong and impossible to notice until a specific resource pack renders wrong.
// Each one is called out at the point where it is reproduced:
//
//   * OBJ text is decoded as US-ASCII, so bytes >= 0x80 become U+FFFD.
//   * A trailing backslash splices the next line, dropping two characters.
//   * `mtllib` keeps only the *last* file name in the document.
//   * `g` and `o` share one "current grouping keyword" state.
//   * Only the first `g`/`o` statement is honoured.
//   * `v`/`vt`/`vn` accept between one and four components; missing components
//     keep FloatTuple's 0.0 default, and a one-component `vt` is (u, 0).
//   * Face indices are relative to the *current* counts, so a face that
//     references vertices declared after it resolves differently.
//   * MTL lines are tokenised by `[ \t\n\r\f]+` and unrecognised tokens inside a
//     texture map statement overwrite the file name.
//   * MtlReader uses the platform default charset, not UTF-8.

#include "wrobj/wrobj_model.hpp"

#include <algorithm>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <string>
#include <string_view>
#include <utility>
#include <vector>

namespace wrobj {
namespace {

constexpr const char* kReplacementChar = "\xEF\xBF\xBD"; // U+FFFD in UTF-8

// ---------------------------------------------------------------------------
// Character decoding
// ---------------------------------------------------------------------------

/// Decode as StandardCharsets.US_ASCII: every byte with the high bit set becomes
/// U+FFFD, everything else is passed through.
///
/// Returns a view of `bytes` itself when no byte needs expanding, which is the
/// common case for an OBJ: the document is then never copied. Only a document
/// with high bytes is materialised in `storage`, and the view aliases that.
std::string_view decodeAscii(std::string_view bytes, std::string& storage) {
    size_t index = 0;
    while (index < bytes.size() && static_cast<unsigned char>(bytes[index]) < 0x80) {
        index++;
    }
    if (index == bytes.size()) {
        return bytes;
    }

    storage.clear();
    storage.reserve(bytes.size() + 16);
    for (const unsigned char value : bytes) {
        if (value >= 0x80) {
            storage += kReplacementChar;
        } else {
            storage.push_back(static_cast<char>(value));
        }
    }
    return storage;
}

// ---------------------------------------------------------------------------
// Text helpers
// ---------------------------------------------------------------------------

inline bool isAsciiDelimiter(char value) {
    return value == ' ' || value == '\t' || value == '\n' || value == '\r' || value == '\f';
}

/// Java String.trim(): strips characters <= U+0020 from both ends.
std::string_view trim(std::string_view text) {
    size_t begin = 0;
    size_t end = text.size();
    while (begin < end && static_cast<unsigned char>(text[begin]) <= 0x20) {
        begin++;
    }
    while (end > begin && static_cast<unsigned char>(text[end - 1]) <= 0x20) {
        end--;
    }
    return text.substr(begin, end - begin);
}

/// Split on whitespace exactly like StringTokenizer with no delimiters returned.
void splitTokens(std::string_view text, std::vector<std::string_view>& out) {
    out.clear();
    size_t index = 0;
    while (index < text.size()) {
        while (index < text.size() && isAsciiDelimiter(text[index])) {
            index++;
        }
        if (index >= text.size()) {
            break;
        }
        const size_t start = index;
        while (index < text.size() && !isAsciiDelimiter(text[index])) {
            index++;
        }
        out.emplace_back(text.substr(start, index - start));
    }
}

bool equalsIgnoreCase(std::string_view left, std::string_view right) {
    if (left.size() != right.size()) {
        return false;
    }
    for (size_t i = 0; i < left.size(); i++) {
        char a = left[i];
        char b = right[i];
        if (a >= 'A' && a <= 'Z') {
            a = static_cast<char>(a - 'A' + 'a');
        }
        if (b >= 'A' && b <= 'Z') {
            b = static_cast<char>(b - 'A' + 'a');
        }
        if (a != b) {
            return false;
        }
    }
    return true;
}

/// strtof over a token too long for parseJavaFloat's stack buffer: the
/// conversion is identical, only the storage is a std::string again. Cold and
/// out of line so the hot per-component path stays small (no real-world
/// component reaches it: the stack buffer holds 63 characters).
[[gnu::cold]] bool parseJavaFloatLongToken(std::string_view token, float& out) {
    const std::string owned(token);
    char* parseEnd = nullptr;
    const float parsed = std::strtof(owned.c_str(), &parseEnd);
    if (parseEnd != owned.c_str() + owned.size()) {
        return false;
    }
    out = parsed;
    return true;
}

/// Java Float.parseFloat for the subset that appears in OBJ/MTL files.
/// Rejects anything Java would reject, including the empty string, because the
/// reference implementation turns those into an IOException or a NumberFormat
/// exception and the fallback path must agree.
bool parseJavaFloat(std::string_view token, float& out) {
    size_t index = 0;
    if (index < token.size() && (token[index] == '+' || token[index] == '-')) {
        index++;
    }
    if (index >= token.size()) {
        return false;
    }

    const std::string_view unsignedPart = token.substr(index);
    if (unsignedPart == "NaN") {
        out = std::numeric_limits<float>::quiet_NaN();
        return true;
    }
    if (unsignedPart == "Infinity") {
        out = token[0] == '-' ? -std::numeric_limits<float>::infinity()
                              : std::numeric_limits<float>::infinity();
        return true;
    }

    size_t digits = 0;
    bool seenDot = false;
    size_t cursor = index;
    while (cursor < token.size()) {
        const char value = token[cursor];
        if (value >= '0' && value <= '9') {
            digits++;
            cursor++;
        } else if (value == '.' && !seenDot) {
            seenDot = true;
            cursor++;
        } else {
            break;
        }
    }
    if (digits == 0) {
        return false;
    }

    if (cursor < token.size() && (token[cursor] == 'e' || token[cursor] == 'E')) {
        size_t exponentCursor = cursor + 1;
        if (exponentCursor < token.size()
                && (token[exponentCursor] == '+' || token[exponentCursor] == '-')) {
            exponentCursor++;
        }
        size_t exponentDigits = 0;
        while (exponentCursor < token.size()
                && token[exponentCursor] >= '0' && token[exponentCursor] <= '9') {
            exponentDigits++;
            exponentCursor++;
        }
        if (exponentDigits == 0) {
            return false;
        }
        cursor = exponentCursor;
    }

    if (cursor < token.size() && (token[cursor] == 'f' || token[cursor] == 'F')) {
        cursor++;
    }
    if (cursor != token.size()) {
        return false;
    }

    // strtof is kept as the conversion: the goldens were generated against
    // its results and `std::from_chars` is NOT assumed to agree on every edge
    // (very long digit strings, the subnormal range and exponent clamping
    // are exactly the kind of detail that differs between correctly-rounded
    // implementations and libc versions). What changes is only the storage:
    // the token is already known to be sign/digits/dot/exponent/f, so it goes
    // into a stack buffer instead of a std::string, which removes one heap
    // allocation per component — the dominant cost of a `v` line. The buffer
    // is NUL-terminated at the token's end exactly like c_str() was; a token
    // that itself contains a NUL stops strtof at the same place in both
    // versions and the component is rejected either way.
    char buffer[64];
    if (token.size() >= sizeof(buffer)) {
        // Absurdly long component (hundreds of digits): same conversion, heap.
        return parseJavaFloatLongToken(token, out);
    }
    std::memcpy(buffer, token.data(), token.size());
    buffer[token.size()] = '\0';
    char* parseEnd = nullptr;
    const float parsed = std::strtof(buffer, &parseEnd);
    if (parseEnd != buffer + token.size()) {
        return false;
    }
    out = parsed;
    return true;
}

/// BufferedReader.readLine() over a text that is already in memory: a line
/// ends at '\n', '\r' or "\r\n", and an unpaired '\r' also terminates, which
/// is what Java does.
///
/// Lines are handed out one at a time as views into the text. The previous
/// implementation materialised every line into a vector first, which cost a
/// counting pass to size that vector, a second pass to fill it and 16 bytes of
/// peak memory per line (1.6 MB for a 100k-line OBJ) without any random
/// access that would have justified it: both readers consume the lines
/// strictly in order.
class LineReader {
public:
    explicit LineReader(std::string_view text) : text_(text) {}

    /// False at the end of the text; otherwise `line` is the next line without
    /// its terminator. Nothing is consumed by a false return.
    bool next(std::string_view& line) {
        if (position_ >= text_.size()) {
            return false;
        }
        const size_t start = position_;
        while (position_ < text_.size() && text_[position_] != '\n' && text_[position_] != '\r') {
            position_++;
        }
        line = text_.substr(start, position_ - start);
        if (position_ < text_.size()) {
            if (text_[position_] == '\r' && position_ + 1 < text_.size() && text_[position_ + 1] == '\n') {
                position_ += 2;
            } else {
                position_++;
            }
        }
        return true;
    }

private:
    std::string_view text_;
    size_t position_ = 0;
};

/// Upper bounds for the v / vt / vn / f arrays of a document.
struct StatementCounts {
    size_t vertices = 0;
    size_t texCoords = 0;
    size_t normals = 0;
    size_t faces = 0;
};

/// Count the lines whose first token is `v`, `vt`, `vn` or `f` (in any case),
/// so parseObj can allocate its four arrays once instead of growing each about
/// 17 times over a 100k-statement document and copying its whole contents on
/// every step.
///
/// Only the line starts are examined; the body of a line is skipped with the
/// terminator scan the reader does, so the pass touches each byte exactly once
/// and does nothing else. A statement is classified the way the main loop
/// classifies its first token (after Java trim, whose leading rule — every
/// character <= U+0020 — is applied here too), which makes every count an
/// upper bound of the statements that survive: a line that fails to parse
/// aborts the whole read anyway, and a continuation line that itself starts
/// with `v` or `f` is counted although the splice merges it into the previous
/// statement. An upper bound is all reserve() needs.
StatementCounts countStatements(std::string_view text) {
    StatementCounts counts;
    // The character at `index`, or '\0' at the end of the text or of a line.
    // An embedded NUL in the middle of a token is not a delimiter in Java (trim
    // strips it at the ends only), so reading it as "line end" can only ever
    // over-count a statement whose first token would have been `v\0` and
    // therefore not `v`.
    const auto at = [text](size_t index) {
        if (index >= text.size() || text[index] == '\n' || text[index] == '\r') {
            return '\0';
        }
        return text[index];
    };
    const auto tokenEnd = [&at](size_t index) {
        const char value = at(index);
        return value == '\0' || isAsciiDelimiter(value);
    };

    // A document without any '\r' (the common case: LF line endings) has one
    // terminator, so its line ends are found with memchr, which the libc
    // vectorises; the byte loop below is only for documents that mix CR.
    const char* const begin = text.data();
    const size_t size = text.size();
    const bool hasCarriageReturn = size != 0 && std::memchr(begin, '\r', size) != nullptr;

    size_t position = 0;
    while (position < size) {
        size_t start = position;
        while (start < size && static_cast<unsigned char>(text[start]) <= 0x20
                && text[start] != '\n' && text[start] != '\r') {
            start++;
        }
        const char first = at(start);
        const char second = at(start + 1);
        if (first == 'v' || first == 'V') {
            if (tokenEnd(start + 1)) {
                counts.vertices++;
            } else if ((second == 't' || second == 'T') && tokenEnd(start + 2)) {
                counts.texCoords++;
            } else if ((second == 'n' || second == 'N') && tokenEnd(start + 2)) {
                counts.normals++;
            }
        } else if ((first == 'f' || first == 'F') && tokenEnd(start + 1)) {
            counts.faces++;
        }

        // Skip the rest of the line, terminator included.
        if (!hasCarriageReturn) {
            const void* lineEnd = std::memchr(begin + position, '\n', size - position);
            position = lineEnd == nullptr
                    ? size
                    : static_cast<size_t>(static_cast<const char*>(lineEnd) - begin) + 1;
            continue;
        }
        while (position < size && text[position] != '\n' && text[position] != '\r') {
            position++;
        }
        if (position < size) {
            if (text[position] == '\r' && position + 1 < size && text[position + 1] == '\n') {
                position += 2;
            } else {
                position++;
            }
        }
    }
    return counts;
}

/// ObjReader's backslash splice: trim, and while it ends with '\', drop two
/// characters and append the next raw line separated by a space.
///
/// `raw` is the line the caller already read from `lines` (the loop needs the
/// reader's own end-of-text signal, which an empty line would hide). The
/// common case (a line that does not end in a backslash) is returned as a
/// view of the line itself, so a document without continuations never copies
/// a single line. A spliced statement is assembled in `storage`, and the
/// returned view aliases it until the next call.
std::string_view spliceLines(LineReader& lines, std::string_view raw, std::string& storage) {
    const std::string_view line(trim(raw));
    if (line.empty() || line.back() != '\\' || line.size() < 2) {
        return line;
    }
    storage.assign(line);
    while (!storage.empty() && storage.back() == '\\' && storage.size() >= 2) {
        storage.resize(storage.size() - 2);
        if (!lines.next(raw)) {
            break;
        }
        storage += ' ';
        storage += raw;
    }
    return storage;
}

/// MtlReader has a subtly different splice: it keeps the raw (already trimmed)
/// string and, after joining, trims the whole result again. A continuation that
/// runs past the end of the text ends the document (`finished`).
std::string_view spliceMtlLines(LineReader& lines, std::string_view raw, bool& finished, std::string& storage) {
    finished = false;
    const std::string_view line(trim(raw));
    if (line.empty() || line.back() != '\\' || line.size() < 2) {
        return line;
    }
    storage.assign(line);
    while (!storage.empty() && storage.back() == '\\' && storage.size() >= 2) {
        storage.resize(storage.size() - 2);
        if (!lines.next(raw)) {
            finished = true;
            return storage;
        }
        storage += ' ';
        storage += raw;
    }
    return storage;
}

// ---------------------------------------------------------------------------
// Float tuple reading (Utils.readFloatTuple / Utils.parseFloats)
// ---------------------------------------------------------------------------

/// A component is absent when the token is missing or not a valid Java float.
/// Utils.parseFloat throws in that case, and Utils.parseFloats leaves the slot
/// null, so the two paths agree on what "absent" means.
struct OptionalFloats {
    bool present[4] = {false, false, false, false};
    float value[4] = {0.0F, 0.0F, 0.0F, 0.0F};

    int count() const {
        for (int i = 0; i < 4; i++) {
            if (!present[i]) {
                return i;
            }
        }
        return 4;
    }
};

void readOptionalFloats(const std::vector<std::string_view>& tokens, size_t firstToken, OptionalFloats& out) {
    for (int i = 0; i < 4; i++) {
        const size_t index = firstToken + static_cast<size_t>(i);
        if (index >= tokens.size()) {
            break;
        }
        float parsed = 0.0F;
        if (!parseJavaFloat(tokens[index], parsed)) {
            break;
        }
        out.present[i] = true;
        out.value[i] = parsed;
    }
}

} // namespace

// ---------------------------------------------------------------------------
// Java-compatible hash and equality
// ---------------------------------------------------------------------------

/// Java Float.floatToIntBits: the raw IEEE-754 bits, with NaN canonicalised.
///
/// Declared before floatEqualsJava because that comparison is defined in terms of these bits.
/// The -0.0 case is the point: its bits differ from +0.0 while C++ == says they are equal.
static int32_t floatBits(float value) {
    if (value != value) {
        return 0x7FC00000;
    }
    int32_t bits = 0;
    std::memcpy(&bits, &value, sizeof(bits));
    return bits;
}

/// Java Float.compare(a, b) == 0 for two float fields, compared by bit pattern.
///
/// Not the same as C++ operator==, and the difference is load-bearing here. Float.compare orders
/// -0.0 below +0.0, so the two are *not* equal, while C++ == reports them equal because IEEE 754
/// says they compare equal. A vertex carrying -0.0 in any component is therefore a distinct
/// vertex to the JVM and a duplicate to a port using ==.
///
/// This is reachable in ordinary use rather than being a corner case: a negative scale multiplies
/// a coordinate of +0.0 into -0.0. The model-scale-negative case does exactly that with its z
/// scale of -1, and the JVM kept 12 distinct vertices where an ==-based port kept 8.
///
/// Comparing bit patterns reproduces Float.compare exactly, except for NaN, which Java
/// canonicalises in floatToIntBits and which is handled here the same way.
static bool floatEqualsJava(float a, float b) {
    const int32_t bitsA = floatBits(a);
    const int32_t bitsB = floatBits(b);
    return bitsA == bitsB;
}

bool vertexEquals(const Vertex& a, const Vertex& b) {
    return floatEqualsJava(a.u, b.u) && floatEqualsJava(a.v, b.v)
            && floatEqualsJava(a.position.x, b.position.x)
            && floatEqualsJava(a.position.y, b.position.y)
            && floatEqualsJava(a.position.z, b.position.z)
            && floatEqualsJava(a.normal.x, b.normal.x)
            && floatEqualsJava(a.normal.y, b.normal.y)
            && floatEqualsJava(a.normal.z, b.normal.z);
}

namespace {

/// Java Float.hashCode(): the raw IEEE-754 bits with NaN canonicalised.
int32_t floatHashBits(float value) {
    if (value != value) {
        return 0x7FC00000;
    }
    int32_t bits = 0;
    std::memcpy(&bits, &value, sizeof(bits));
    return bits;
}

uint64_t mixHash(uint64_t hash, uint64_t value) {
    hash ^= value;
    hash *= 0x100000001B3ULL;
    return hash;
}

} // namespace

uint64_t vertexHash(const Vertex& vertex) {
    // Object.hash(position, normal, u, v) over Objects.hash-coded components.
    // Values are exact rather than Java's modulo-2^32 packing, but the ordering
    // guarantee that matters is only "equal vertices hash equally".
    uint64_t hash = 0xCBF29CE484222325ULL;
    hash = mixHash(hash, static_cast<uint64_t>(static_cast<uint32_t>(floatHashBits(vertex.position.x))));
    hash = mixHash(hash, static_cast<uint64_t>(static_cast<uint32_t>(floatHashBits(vertex.position.y))));
    hash = mixHash(hash, static_cast<uint64_t>(static_cast<uint32_t>(floatHashBits(vertex.position.z))));
    hash = mixHash(hash, static_cast<uint64_t>(static_cast<uint32_t>(floatHashBits(vertex.normal.x))));
    hash = mixHash(hash, static_cast<uint64_t>(static_cast<uint32_t>(floatHashBits(vertex.normal.y))));
    hash = mixHash(hash, static_cast<uint64_t>(static_cast<uint32_t>(floatHashBits(vertex.normal.z))));
    hash = mixHash(hash, static_cast<uint64_t>(static_cast<uint32_t>(floatHashBits(vertex.u))));
    hash = mixHash(hash, static_cast<uint64_t>(static_cast<uint32_t>(floatHashBits(vertex.v))));
    return hash;
}

// ---------------------------------------------------------------------------
// ObjDocument lookup helpers
// ---------------------------------------------------------------------------

int32_t ObjDocument::findGroup(const std::string& name) const {
    for (size_t i = 0; i < groups.size(); i++) {
        if (groups[i].name == name) {
            return static_cast<int32_t>(i);
        }
    }
    return -1;
}

int32_t ObjDocument::findMaterialGroup(const std::string& name) const {
    for (size_t i = 0; i < materialGroups.size(); i++) {
        if (materialGroups[i].name == name) {
            return static_cast<int32_t>(i);
        }
    }
    return -1;
}

// ---------------------------------------------------------------------------
// OBJ parsing
// ---------------------------------------------------------------------------

bool parseObj(std::string_view content, ObjDocument& out) {
    out = ObjDocument();
    // Pure-ASCII documents (the overwhelmingly common case) are parsed in
    // place: decodeAscii returns a view of the content and nothing is copied.
    std::string decodedStorage;
    const std::string_view decoded = decodeAscii(content, decodedStorage);

    // One pass over the line starts sizes the v/vt/vn/f arrays once (upper
    // bounds, see countStatements). Without it a 100k-statement OBJ reallocates
    // each array ~17 times, copying its whole contents every time.
    const StatementCounts counts = countStatements(decoded);
    out.vertices.reserve(counts.vertices);
    out.texCoords.reserve(counts.texCoords);
    out.normals.reserve(counts.normals);
    out.faces.reserve(counts.faces);

    // DefaultObj's constructor installs a "default" group before parsing starts,
    // so a file with no `g` statement still yields one group named "default".
    out.groups.push_back(ObjGroup{"default", {}});
    out.groupCreatedAtFace.push_back(-1);
    out.materialGroups.push_back(ObjGroup{"default", {}});

    // Group names are owned strings, not views into the current line: the line
    // buffer is reused for the next statement, and DefaultObj keeps the names for
    // the lifetime of the document.
    std::vector<std::string> activeGroupNames{"default"};
    // The ObjGroup slot of every active group name, resolved the first time a
    // face needs it. Groups are only ever appended, so a resolved slot stays
    // valid until the next `g`/`o` statement rebuilds the name list. This
    // replaces a linear findGroup() scan over all groups for every face.
    std::vector<int32_t> activeGroupIndices(1, 0);
    std::string activeMaterialGroupName;
    // The materialGroups slot of activeMaterialGroupName (-1 = not resolved
    // yet). The same argument as above makes it stable while the name holds.
    int32_t activeMaterialIndex = -1;
    bool activeMaterialIndexValid = false;
    std::string groupingKeyword;
    bool groupingKeywordSet = false;

    LineReader lines(decoded);
    std::vector<std::string_view> tokens;
    tokens.reserve(8);
    std::vector<std::string_view> names;
    std::string_view raw;
    // Scratch for the per-face index lists: reused across faces so the three
    // vectors never reallocate after the first few faces (the face keeps a
    // copy of exactly its own size).
    std::vector<int32_t> vertexIndices;
    std::vector<int32_t> texCoordIndices;
    std::vector<int32_t> normalIndices;
    std::string lineStorage;

    while (lines.next(raw)) {
        // A view into the line unless it is a backslash splice (see spliceLines).
        const std::string_view line = spliceLines(lines, raw, lineStorage);
        const std::string_view trimmedLine = trim(line);
        if (trimmedLine.empty()) {
            continue;
        }

        splitTokens(trimmedLine, tokens);
        if (tokens.empty()) {
            continue;
        }

        // Dispatch on the first character, ASCII-folded with | 0x20: for the
        // six letters below that is exact (no other byte maps onto a letter),
        // and the full case-insensitive comparison then decides the match the
        // way the old lowercased-string comparisons did. The statement types
        // are mutually exclusive, so the order of the tests is free; the
        // vertices and faces go first and a comment line (`#`) or any unknown
        // keyword leaves the switch without a single string comparison.
        const std::string_view identifier = tokens[0];
        const char first = identifier.empty()
                ? '\0'
                : static_cast<char>(static_cast<unsigned char>(identifier[0]) | 0x20);
        switch (first) {
            case 'v':
                if (equalsIgnoreCase(identifier, "v") || equalsIgnoreCase(identifier, "vt")
                        || equalsIgnoreCase(identifier, "vn")) {
                    OptionalFloats values;
                    readOptionalFloats(tokens, 1, values);
                    if (values.count() == 0) {
                        // Utils.readFloatTuple throws on a malformed component, and
                        // ObjReader propagates it, aborting the whole read.
                        return false;
                    }
                    // identifier is one of v / vt / vn (any case); its second
                    // character tells them apart.
                    if (identifier.size() == 1) {
                        out.vertices.push_back(Vec3f(values.value[0], values.value[1], values.value[2]));
                        // A face may reference this vertex before the counter advances,
                        // exactly like ObjReader's vertexCounter.
                    } else if (identifier[1] == 't' || identifier[1] == 'T') {
                        out.texCoords.push_back(Vec3f(values.value[0], values.value[1], values.value[2]));
                    } else {
                        out.normals.push_back(Vec3f(values.value[0], values.value[1], values.value[2]));
                    }
                }
                continue;
            case 'm':
                if (equalsIgnoreCase(identifier, "mtllib")) {
                    // ObjReader keeps only the last `mtllib` name and only ever one of
                    // them. The caller resolves the MTL content, so this statement is
                    // recorded as "seen" and otherwise ignored.
                    out.hasMtlLib = true;
                }
                continue;
            case 'u':
                if (equalsIgnoreCase(identifier, "usemtl")) {
                    const size_t offset = std::min<size_t>(6, line.size());
                    const std::string_view name = trim(line.substr(offset));
                    if (!name.empty()) {
                        activeMaterialGroupName.assign(name);
                        activeMaterialIndexValid = false;
                    }
                }
                continue;
            case 'g':
            case 'o':
                if (equalsIgnoreCase(identifier, "g") || equalsIgnoreCase(identifier, "o")) {
                    // ObjReader tracks one "groupOrObject" keyword: a different keyword
                    // is ignored until it appears again.
                    if (groupingKeywordSet && !equalsIgnoreCase(groupingKeyword, identifier)) {
                        continue;
                    }
                    groupingKeyword.assign(identifier);
                    groupingKeywordSet = true;
                    const size_t offset = std::min<size_t>(1, line.size());
                    const std::string_view remainder = trim(line.substr(offset));
                    splitTokens(remainder, names);
                    activeGroupNames.clear();
                    if (names.empty()) {
                        // DefaultObj.setActiveGroupNames replaces an empty name list with
                        // the "default" group.
                        activeGroupNames.emplace_back("default");
                    } else {
                        for (const std::string_view name : names) {
                            activeGroupNames.emplace_back(name);
                        }
                    }
                    activeGroupIndices.assign(activeGroupNames.size(), -1);
                }
                continue;
            case 'f':
                // The only statement that falls through to the face parser.
                if (!equalsIgnoreCase(identifier, "f")) {
                    continue;
                }
                break;
            default:
                continue;
        }

        // --- ObjFaceParser: strict index syntax on the raw (untrimmed) line ---
        vertexIndices.clear();
        texCoordIndices.clear();
        normalIndices.clear();
        bool foundTexCoords = false;
        bool foundNormals = false;

        {
            const char* data = line.data();
            size_t length = line.size();
            size_t index = 0;
            auto skipSpaces = [&]() {
                while (index < length && data[index] == ' ') {
                    index++;
                }
            };
            auto parseNonzeroInt = [&]() -> int32_t {
                bool negate = false;
                if (index < length && data[index] == '-') {
                    negate = true;
                    index++;
                    skipSpaces();
                    if (index >= length) {
                        return 0;
                    }
                }
                int32_t parsed = 0;
                if (index < length && data[index] >= '0' && data[index] <= '9') {
                    parsed = data[index] - '0';
                    index++;
                    while (index < length && data[index] >= '0' && data[index] <= '9') {
                        parsed = parsed * 10 + (data[index] - '0');
                        index++;
                    }
                }
                return negate ? -parsed : parsed;
            };

            // ObjFaceParser.skipSpaces() then the 'f'/'F' check. Note that
            // ObjReader already trimmed the line, so the leading spaces the
            // parser skips are the ones after the 'f' keyword.
            skipSpaces();
            if (index >= length || (data[index] != 'f' && data[index] != 'F')) {
                return false; // ObjFaceParser throws IOException
            }
            index++;

            int32_t count = 0;
            while (true) {
                skipSpaces();
                if (index >= length) {
                    break;
                }
                const int32_t vertexIndex = parseNonzeroInt();
                if (vertexIndex == 0) {
                    return false; // "Could not read vertex index"
                }
                if (count >= static_cast<int32_t>(vertexIndices.size())) {
                    vertexIndices.push_back(vertexIndex);
                    texCoordIndices.push_back(0);
                    normalIndices.push_back(0);
                } else {
                    vertexIndices[static_cast<size_t>(count)] = vertexIndex;
                }
                count++;

                skipSpaces();
                if (index >= length || data[index] != '/') {
                    continue;
                }
                index++;
                skipSpaces();
                if (index >= length) {
                    return false; // "Unexpected end of input after '/'"
                }
                const int32_t texCoordIndex = parseNonzeroInt();
                if (texCoordIndex != 0) {
                    texCoordIndices[static_cast<size_t>(count - 1)] = texCoordIndex;
                    foundTexCoords = true;
                }

                skipSpaces();
                if (index >= length || data[index] != '/') {
                    continue;
                }
                index++;
                skipSpaces();
                if (index >= length) {
                    return false;
                }
                const int32_t normalIndex = parseNonzeroInt();
                if (normalIndex == 0) {
                    return false; // "Could not read normal index"
                }
                normalIndices[static_cast<size_t>(count - 1)] = normalIndex;
                foundNormals = true;
            }

            // ObjFaceParser.getVertexIndices() copies the first `count` entries.
            // A count larger than the buffer is impossible here because the buffer
            // also holds a slot for every index pushed so far.
            vertexIndices.resize(static_cast<size_t>(count));
            texCoordIndices.resize(foundTexCoords ? static_cast<size_t>(count) : 0);
            normalIndices.resize(foundNormals ? static_cast<size_t>(count) : 0);
        }

        if (vertexIndices.empty()) {
            continue;
        }

        // ObjReader.makeIndicesAbsolute, evaluated against the counts as they are
        // *at this point in the file*, not the final totals.
        const int32_t vertexCount = static_cast<int32_t>(out.vertices.size());
        const int32_t texCoordCount = static_cast<int32_t>(out.texCoords.size());
        const int32_t normalCount = static_cast<int32_t>(out.normals.size());
        for (int32_t& value : vertexIndices) {
            value = value < 0 ? value + vertexCount : value - 1;
        }
        for (int32_t& value : texCoordIndices) {
            value = value < 0 ? value + texCoordCount : value - 1;
        }
        for (int32_t& value : normalIndices) {
            value = value < 0 ? value + normalCount : value - 1;
        }

        // DefaultObj.addFace: rejected here because checkIndices() throws.
        for (const int32_t value : vertexIndices) {
            if (value < 0 || value >= vertexCount) {
                return false;
            }
        }
        for (const int32_t value : texCoordIndices) {
            if (value < 0 || value >= texCoordCount) {
                return false;
            }
        }
        for (const int32_t value : normalIndices) {
            if (value < 0 || value >= normalCount) {
                return false;
            }
        }

        const size_t faceIndex = out.faces.size();

        // DefaultObj.addFace: the face joins the active material group when one is
        // active. Note that the "default" material group exists from construction
        // but stays empty unless a `usemtl default` statement names it, because
        // activeMaterialGroup stays null until the first usemtl.
        if (!activeMaterialGroupName.empty()) {
            if (!activeMaterialIndexValid) {
                int32_t materialIndex = out.findMaterialGroup(activeMaterialGroupName);
                if (materialIndex < 0) {
                    out.materialGroups.push_back(ObjGroup{activeMaterialGroupName, {}});
                    materialIndex = static_cast<int32_t>(out.materialGroups.size()) - 1;
                }
                activeMaterialIndex = materialIndex;
                activeMaterialIndexValid = true;
            }
            out.materialGroups[static_cast<size_t>(activeMaterialIndex)].faceIndices.push_back(
                    static_cast<int32_t>(faceIndex));
        }

        // DefaultObj.addFace also assigns the face to every active group, creating
        // the group objects on first use.
        for (size_t k = 0; k < activeGroupNames.size(); k++) {
            int32_t groupIndex = activeGroupIndices[k];
            if (groupIndex < 0) {
                groupIndex = out.findGroup(activeGroupNames[k]);
                if (groupIndex < 0) {
                    out.groups.push_back(ObjGroup{activeGroupNames[k], {}});
                    groupIndex = static_cast<int32_t>(out.groups.size()) - 1;
                    out.groupCreatedAtFace.push_back(static_cast<int32_t>(faceIndex));
                }
                activeGroupIndices[k] = groupIndex;
            }
            out.groups[static_cast<size_t>(groupIndex)].faceIndices.push_back(static_cast<int32_t>(faceIndex));
        }

        // The scratch lists are copied into the face at its exact size; the face
        // owns its own arrays and the scratch keeps its capacity for the next
        // face. The material group stays with the face so that later stages can
        // split by material exactly where the reference implementation does.
        ParsedFace& face = out.faces.emplace_back();
        face.v.assign(vertexIndices.begin(), vertexIndices.end());
        face.vt.assign(texCoordIndices.begin(), texCoordIndices.end());
        face.vn.assign(normalIndices.begin(), normalIndices.end());
        face.materialKey = activeMaterialGroupName;
    }

    return true;
}

// ---------------------------------------------------------------------------
// MTL parsing
// ---------------------------------------------------------------------------

namespace {

void applyTextureOptions(Mtl& mtl, const std::vector<std::string_view>& tokens, size_t firstToken) {
    // MtlReader.readTextureOptions: options are consumed with their arguments and
    // every other token *overwrites* the file name, so the last bare token wins.
    size_t index = firstToken;
    while (index < tokens.size()) {
        const std::string_view option = tokens[index];
        index++;
        if (equalsIgnoreCase(option, "-blendu") || equalsIgnoreCase(option, "-blendv")
                || equalsIgnoreCase(option, "-cc") || equalsIgnoreCase(option, "-clamp")) {
            index++;
        } else if (equalsIgnoreCase(option, "-boost") || equalsIgnoreCase(option, "-texres")
                || equalsIgnoreCase(option, "-bm") || equalsIgnoreCase(option, "-imfchan")
                || equalsIgnoreCase(option, "-type")) {
            index++;
        } else if (equalsIgnoreCase(option, "-mm")) {
            index += 2;
        } else if (equalsIgnoreCase(option, "-o") || equalsIgnoreCase(option, "-s")
                || equalsIgnoreCase(option, "-t")) {
            index += 3;
        } else {
            mtl.mapKd.assign(option);
        }
    }
}

} // namespace

bool parseMtl(std::string_view content, std::vector<Mtl>& out) {
    out.clear();

    // MtlReader.read(InputStream) uses the platform default charset. On Windows
    // that is a code page, on Linux usually UTF-8; MTL files reference texture
    // paths, so a non-ASCII byte only ever affects a path that would not resolve
    // anyway. Bytes are passed through unchanged.
    LineReader lines(content);

    std::vector<std::string_view> tokens;
    tokens.reserve(8);
    std::string lineStorage;
    std::string_view raw;
    size_t currentIndex = static_cast<size_t>(-1);

    while (lines.next(raw)) {
        bool finished = false;
        // A view of the line unless a backslash splice had to be assembled.
        const std::string_view line = spliceMtlLines(lines, raw, finished, lineStorage);
        if (finished) {
            break;
        }
        const std::string_view trimmedLine = trim(line);
        if (trimmedLine.empty()) {
            continue;
        }

        if (trimmedLine.size() >= 6 && trimmedLine.substr(0, 6) == "newmtl") {
            const std::string_view name = trim(trimmedLine.substr(6));
            out.push_back(Mtl{});
            out.back().name.assign(name);
            currentIndex = out.size() - 1;
            continue;
        }

        if (trimmedLine[0] == '#') {
            continue;
        }
        if (currentIndex == static_cast<size_t>(-1)) {
            return false; // MtlReader throws "Missing newmtl statement before ..."
        }

        splitTokens(trimmedLine, tokens);
        if (tokens.empty()) {
            continue;
        }
        Mtl& mtl = out[currentIndex];
        const std::string_view command = tokens[0];

        if (equalsIgnoreCase(command, "Kd")) {
            OptionalFloats values;
            readOptionalFloats(tokens, 1, values);
            if (values.present[0]) {
                mtl.hasKd = true;
                mtl.kdR = values.value[0];
                mtl.kdG = values.value[1];
                mtl.kdB = values.value[2];
            }
        } else if (equalsIgnoreCase(command, "d")) {
            size_t index = 1;
            if (index < tokens.size() && equalsIgnoreCase(tokens[index], "-halo")) {
                index++;
            }
            float value = 0.0F;
            if (index < tokens.size() && parseJavaFloat(tokens[index], value)) {
                mtl.hasDissolve = true;
                mtl.dissolve = value;
            }
        } else if (equalsIgnoreCase(command, "Tr")) {
            float value = 0.0F;
            if (tokens.size() > 1 && parseJavaFloat(tokens[1], value)) {
                mtl.hasDissolve = true;
                mtl.dissolve = 1.0F - value;
            }
        } else if (equalsIgnoreCase(command, "map_Kd")) {
            applyTextureOptions(mtl, tokens, 1);
        }
        // Every other statement is irrelevant to this pipeline. Ka/Ks/Kd/Ns/etc.
        // are parsed by the reference reader but never read by ObjModelLoader.
    }

    return true;
}

} // namespace wrobj
