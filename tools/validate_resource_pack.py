#!/usr/bin/env python3
"""Offline validator for MTR-Yanyang resource packs.

Checks, without starting Minecraft, the problems the mod currently only discovers through
runtime fault tolerance:

  * missing files referenced by mtr_custom_resources.json (models, textures, vehicle
    property / position definition files, lift and sign textures);
  * missing textures referenced indirectly: OBJ mtllib -> .mtl -> map_Kd, and the twelve
    gangway / barrier panel textures of a vehicle model properties file;
  * OBJ face structure: faces with fewer than 3 vertices are silently dropped by the
    loader, out-of-range indices make the whole model fail to parse, and mixed face sizes
    are reported with the primitive mode the mod will use (TRIANGLES for OBJ, QUADS for
    Blockbench) and the multi-instance batching behaviour that follows from it;
  * model properties parts whose OBJ group (`g`) / Blockbench outliner names or
    position definition names do not exist in the referenced files (the runtime skips
    these silently);
  * duplicate resource ids within a pack;
  * basic Blockbench model structure (resolution / elements / outliner).

The identifier -> file path mapping replicates CustomResourceTools#formatIdentifier:
lower-case, each ':' segment sanitised to [a-z0-9/._-], truncated at the first '.', the
requested extension appended, and the namespace defaulting to "minecraft" when absent.

Usage:
    python3 tools/validate_resource_pack.py <pack-directory-or-zip> [--quiet]

Exit codes: 0 = no errors (warnings allowed), 1 = errors found, 2 = usage/input error.
"""

import argparse
import json
import os
import re
import sys
import zipfile

MANIFEST_NAME = "mtr_custom_resources.json"
PENDING_MANIFEST_NAME = "mtr_custom_resources_pending_migration.json"
LEGACY_RAILS_DIR = "rails"          # mtrsteamloco namespace only
LEGACY_OBJECTS_DIR = "eyecandies"
MODEL_PROPERTIES_TEXTURE_FIELDS = [
    "gangwayInnerSideResource", "gangwayInnerTopResource", "gangwayInnerBottomResource",
    "gangwayOuterSideResource", "gangwayOuterTopResource", "gangwayOuterBottomResource",
    "barrierInnerSideResource", "barrierInnerTopResource", "barrierInnerBottomResource",
    "barrierOuterSideResource", "barrierOuterTopResource", "barrierOuterBottomResource",
]
MTL_SINGLE_ARG_FLAGS = {"-blendu", "-blendv", "-cc", "-clamp", "-boost", "-texres", "-bm", "-imfchan", "-type"}
MTL_TRIPLE_ARG_FLAGS = {"-o", "-s", "-t"}
MTL_DOUBLE_ARG_FLAGS = {"-mm"}


class Pack:
    """A resource pack: a directory containing assets/, or a zip with the same layout."""

    def __init__(self, path):
        self.path = path
        self.zip_file = None
        if os.path.isdir(path):
            self.root = path
        elif os.path.isfile(path) and path.lower().endswith(".zip"):
            self.root = None
            self.zip_file = zipfile.ZipFile(path)
        else:
            raise ValueError(f"{path} is neither a directory nor a .zip file")

    def exists(self, relative_path):
        if self.zip_file is not None:
            try:
                self.zip_file.getinfo(relative_path)
                return True
            except KeyError:
                return False
        return os.path.isfile(os.path.join(self.root, relative_path))

    def read_text(self, relative_path):
        if self.zip_file is not None:
            try:
                return self.zip_file.read(relative_path).decode("utf-8", errors="replace")
            except KeyError:
                return None
        full = os.path.join(self.root, relative_path)
        if not os.path.isfile(full):
            return None
        with open(full, encoding="utf-8", errors="replace") as handle:
            return handle.read()

    def iter_names(self):
        if self.zip_file is not None:
            return [name for name in self.zip_file.namelist() if not name.endswith("/")]
        names = []
        for directory, _, files in os.walk(self.root):
            for name in files:
                names.append(os.path.relpath(os.path.join(directory, name), self.root).replace(os.sep, "/"))
        return names


def sanitize_segment(segment):
    return re.sub(r"[^a-z0-9/._-]", "_", segment)


def format_identifier(text, extension, default=None):
    """CustomResourceTools#formatIdentifier + formatIdentifierWithDefault."""
    if text is None or text == "":
        return default
    segments = [sanitize_segment(part) for part in text.lower().split(":")]
    formatted = ":".join(segments)
    formatted = formatted.split(".")[0] + "." + extension
    if ":" not in formatted:
        formatted = "minecraft:" + formatted
    namespace, _, path = formatted.partition(":")
    return f"assets/{namespace}/{path}"


def resolve_same_path(base_identifier, resource, extension, default=None):
    """CustomResourceTools#getResourceFromSamePath."""
    if resource is None or resource == "":
        return default
    if ":" in resource:
        return format_identifier(resource, extension, default)
    segments = base_identifier.lower().split(":")
    namespace = segments[0] if len(segments) > 1 else "minecraft"
    path = segments[-1].split("/")
    path[-1] = resource
    return format_identifier(":".join([namespace, "/".join(path)]), extension, default)


class Reporter:
    def __init__(self, quiet):
        self.quiet = quiet
        self.errors = 0
        self.warnings = 0

    def error(self, message):
        self.errors += 1
        print(f"ERROR   {message}")

    def warning(self, message):
        self.warnings += 1
        if not self.quiet:
            print(f"warning {message}")


def parse_obj(text):
    """Returns (vertex_count, faces, mtllib, groups, out_of_range) mirroring the loader."""
    vertex_count = 0
    faces = []          # list of vertex counts per face
    mtllib = None       # last mtllib wins
    groups = set()      # g names
    out_of_range = False
    for raw_line in text.splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split()
        keyword = parts[0]
        if keyword == "v":
            vertex_count += 1
        elif keyword == "mtllib" and len(parts) >= 2:
            mtllib = parts[-1]
        elif keyword == "g" and len(parts) >= 2:
            groups.update(parts[1:])
        elif keyword == "f":
            corners = parts[1:]
            faces.append(len(corners))
            for corner in corners:
                index_text = corner.split("/")[0]
                if not index_text:
                    continue
                try:
                    index = int(index_text)
                except ValueError:
                    out_of_range = True
                    continue
                resolved = index + vertex_count if index < 0 else index - 1
                if resolved < 0 or resolved >= vertex_count:
                    out_of_range = True
    return vertex_count, faces, mtllib, groups, out_of_range


def parse_mtl_map_kd(text):
    """Returns the effective map_Kd file name per material (last bare token wins)."""
    textures = {}
    material = None
    for raw_line in text.splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split()
        keyword = parts[0]
        if keyword == "newmtl" and len(parts) >= 2:
            material = " ".join(parts[1:])
        elif keyword == "map_Kd" and material is not None:
            tokens = parts[1:]
            file_name = None
            i = 0
            while i < len(tokens):
                token = tokens[i]
                if token in MTL_TRIPLE_ARG_FLAGS:
                    i += 4
                elif token in MTL_DOUBLE_ARG_FLAGS:
                    i += 3
                elif token in MTL_SINGLE_ARG_FLAGS:
                    i += 2
                else:
                    file_name = token
                    i += 1
            textures[material] = file_name
    return textures


def load_json(reporter, pack, relative_path, context):
    text = pack.read_text(relative_path)
    if text is None:
        return None
    try:
        return json.loads(text)
    except ValueError as error:
        reporter.error(f"{context}: invalid JSON in {relative_path}: {error}")
        return None


def check_file_exists(reporter, pack, relative_path, context, reference):
    if relative_path is None:
        return False
    if not pack.exists(relative_path):
        reporter.error(f"{context}: missing file {relative_path} (referenced as \"{reference}\")")
        return False
    return True


def check_obj(reporter, pack, relative_path, context, model_identifier):
    text = pack.read_text(relative_path)
    if text is None:
        reporter.error(f"{context}: cannot read OBJ {relative_path}")
        return set()
    vertex_count, faces, mtllib, groups, out_of_range = parse_obj(text)
    if out_of_range:
        reporter.error(f"{context}: OBJ {relative_path} has face indices outside the vertex range — "
                       "the runtime loader rejects the whole model and it renders empty")
    small_faces = sum(1 for count in faces if count < 3)
    if small_faces:
        reporter.warning(f"{context}: OBJ {relative_path} has {small_faces} face(s) with fewer than 3 vertices — "
                         "the loader silently drops them")
    mixed = len({count for count in faces if count >= 3}) > 1
    if mixed:
        reporter.warning(f"{context}: OBJ {relative_path} mixes face sizes — every face is fan-triangulated "
                         "(TRIANGLES mode); non-planar n-gons may distort")
    ngons = sum(1 for count in faces if count > 4)
    if ngons:
        reporter.warning(f"{context}: OBJ {relative_path} has {ngons} face(s) with more than 4 vertices — "
                         "fan-triangulated at load; verify they are planar")
    if mtllib:
        mtl_path = resolve_same_path(model_identifier, mtllib.replace("\\", "/"), "mtl")
        if not check_file_exists(reporter, pack, mtl_path, context, mtllib):
            return groups
        mtl_text = pack.read_text(mtl_path)
        if mtl_text is None:
            return groups
        for material, texture in parse_mtl_map_kd(mtl_text).items():
            if texture:
                texture_path = resolve_same_path(model_identifier, texture.replace("\\", "/"), "png")
                check_file_exists(reporter, pack, texture_path, f"{context} (material \"{material}\")", texture)
    return groups


def check_bbmodel(reporter, pack, relative_path, context):
    model = load_json(reporter, pack, relative_path, context)
    if model is None:
        return set()
    for key in ("resolution", "elements"):
        if key not in model:
            reporter.error(f"{context}: Blockbench model {relative_path} has no \"{key}\" — the loader cannot build it")
    names = set()

    def walk(outliner):
        for entry in outliner:
            if isinstance(entry, str):
                names.add(entry)
            elif isinstance(entry, dict):
                if "name" in entry:
                    names.add(entry["name"])
                for child_key in ("children", "outliner"):
                    if child_key in entry and isinstance(entry[child_key], list):
                        walk(entry[child_key])

    for key in ("outliner", "groups"):
        if isinstance(model.get(key), list):
            walk(model[key])
    return names


def check_model(reporter, pack, model_reference, context):
    """Validates a modelResource reference; returns the set of group / outliner names."""
    if not model_reference:
        return set()
    if model_reference.lower().endswith(".bbmodel"):
        path = format_identifier(model_reference, "bbmodel")
        if check_file_exists(reporter, pack, path, context, model_reference):
            return check_bbmodel(reporter, pack, path, context)
        return set()
    if model_reference.lower().endswith(".obj"):
        path = format_identifier(model_reference, "obj")
        if check_file_exists(reporter, pack, path, context, model_reference):
            return check_obj(reporter, pack, path, context, model_reference)
        return set()
    reporter.error(f"{context}: model \"{model_reference}\" has an unknown extension (expected .obj or .bbmodel) — "
                   "the runtime logs \"Invalid model type\" and builds an empty model")
    return set()


def check_position_definitions(reporter, pack, reference, context):
    if not reference:
        return set()
    path = format_identifier(reference, "json")
    definitions = load_json(reporter, pack, path, context)
    if definitions is None:
        if not pack.exists(path):
            reporter.error(f"{context}: missing position definitions file {path} (referenced as \"{reference}\")")
        return set()
    return {entry.get("name") for entry in definitions.get("positionDefinitions", []) if isinstance(entry, dict)}


def check_model_properties(reporter, pack, reference, context, group_names, position_names):
    if not reference:
        return
    path = format_identifier(reference, "json")
    properties = load_json(reporter, pack, path, context)
    if properties is None:
        if not pack.exists(path):
            reporter.error(f"{context}: missing model properties file {path} (referenced as \"{reference}\")")
        return
    for field in MODEL_PROPERTIES_TEXTURE_FIELDS:
        texture = properties.get(field)
        if texture and not texture.startswith("dynamic/"):
            texture_path = format_identifier(texture, "png")
            check_file_exists(reporter, pack, texture_path, f"{context} ({field})", texture)
    for part in properties.get("parts", []):
        if not isinstance(part, dict):
            continue
        part_name = ", ".join(part.get("names", [])) or "(unnamed part)"
        for name in part.get("names", []):
            if group_names and name not in group_names:
                reporter.warning(f"{context}: model properties part \"{part_name}\" references group \"{name}\" "
                                 f"which does not exist in the model — the part is skipped silently at runtime")
        for name in part.get("positionDefinitions", []):
            if position_names and name not in position_names:
                reporter.warning(f"{context}: model properties part \"{part_name}\" references position definition "
                                 f"\"{name}\" which does not exist — seats in this part are skipped silently at runtime")


def check_ids(reporter, entries, label):
    seen = set()
    for entry in entries:
        if not isinstance(entry, dict):
            continue
        identifier = entry.get("id")
        if identifier is None:
            continue
        if identifier in seen:
            reporter.error(f"duplicate {label} id \"{identifier}\" — the loader keeps only the last entry")
        seen.add(identifier)


def validate_manifest(reporter, pack, manifest_relative_path, manifest):
    rails = manifest.get("rails", [])
    check_ids(reporter, rails, "rail")
    for entry in rails:
        if not isinstance(entry, dict):
            continue
        context = f"rail \"{entry.get('id')}\""
        check_model(reporter, pack, entry.get("modelResource"), context)
        texture = entry.get("textureResource")
        if texture:
            check_file_exists(reporter, pack, format_identifier(texture, "png"), context, texture)

    objects = manifest.get("objects", [])
    check_ids(reporter, objects, "object")
    for entry in objects:
        if not isinstance(entry, dict):
            continue
        context = f"object \"{entry.get('id')}\""
        check_model(reporter, pack, entry.get("modelResource"), context)
        texture = entry.get("textureResource")
        if texture:
            check_file_exists(reporter, pack, format_identifier(texture, "png"), context, texture)

    lifts = manifest.get("lifts", [])
    check_ids(reporter, lifts, "lift")
    for entry in lifts:
        if not isinstance(entry, dict):
            continue
        context = f"lift \"{entry.get('id')}\""
        texture = entry.get("textureResource")
        if texture:
            check_file_exists(reporter, pack, format_identifier(texture, "png"), context, texture)

    signs = manifest.get("signs", [])
    check_ids(reporter, signs, "sign")
    for entry in signs:
        if not isinstance(entry, dict):
            continue
        context = f"sign \"{entry.get('id')}\""
        texture = entry.get("textureResource")
        if texture:
            check_file_exists(reporter, pack, format_identifier(texture, "png"), context, texture)

    vehicles = manifest.get("vehicles", [])
    check_ids(reporter, vehicles, "vehicle")
    for entry in vehicles:
        if not isinstance(entry, dict):
            continue
        context = f"vehicle \"{entry.get('id')}\""
        for model in entry.get("models", []):
            if not isinstance(model, dict):
                continue
            model_reference = model.get("modelResource")
            group_names = check_model(reporter, pack, model_reference, context)
            texture = model.get("textureResource")
            if texture:
                check_file_exists(reporter, pack, format_identifier(texture, "png"), context, texture)
            position_names = check_position_definitions(reporter, pack, model.get("positionDefinitionsResource"), context)
            check_model_properties(reporter, pack, model.get("modelPropertiesResource"), context, group_names, position_names)


def validate_legacy(reporter, pack, manifest, namespace):
    trains = manifest.get("custom_trains", {})
    for key, entry in trains.items():
        if not isinstance(entry, dict):
            continue
        context = f"legacy train \"{key}\""
        models = str(entry.get("model", "")).split("|")
        for model_reference in models:
            model_reference = model_reference.strip()
            if model_reference:
                check_model(reporter, pack, model_reference, context)
        texture = entry.get("texture_id")
        if texture:
            check_file_exists(reporter, pack, format_identifier(texture, "png"), context, texture)
        gangway = entry.get("gangway_connection_id") or texture
        if gangway:
            for suffix in ("_connector_side.png", "_connector_roof.png", "_connector_floor.png", "_connector_exterior.png"):
                check_file_exists(reporter, pack, format_identifier(gangway + suffix, "png"), context, gangway + suffix)
        barrier = entry.get("train_barrier_id")
        if barrier:
            check_file_exists(reporter, pack, format_identifier(barrier + "_exterior.png", "png"), context, barrier + "_exterior.png")

    for key, entry in manifest.get("custom_signs", {}).items():
        if not isinstance(entry, dict):
            continue
        context = f"legacy sign \"{key}\""
        texture = entry.get("texture_id")
        if texture:
            check_file_exists(reporter, pack, format_identifier(texture, "png"), context, texture)


def validate_legacy_directories(reporter, pack):
    for directory, label in ((LEGACY_RAILS_DIR, "rail"), (LEGACY_OBJECTS_DIR, "object")):
        prefix = f"assets/mtrsteamloco/{directory}/"
        for name in pack.iter_names():
            if not name.startswith(prefix) or not name.endswith(".json"):
                continue
            context = f"legacy {label} \"{name[len(prefix):]}\""
            entry = load_json(reporter, pack, name, context)
            if entry is None:
                if not pack.exists(name):
                    reporter.error(f"{context}: missing file {name}")
                continue
            if label == "rail" and isinstance(entry, dict) and "model" not in entry:
                for sub_key, sub_entry in entry.items():
                    if isinstance(sub_entry, dict):
                        validate_legacy_entry(reporter, pack, sub_entry, f"legacy rail \"{sub_key}\"", label)
            else:
                validate_legacy_entry(reporter, pack, entry, context, label)


def validate_legacy_entry(reporter, pack, entry, context, label):
    model_reference = entry.get("model")
    if model_reference:
        check_model(reporter, pack, model_reference, context)
    texture = entry.get("textureId") or entry.get("texture_id")
    if texture:
        check_file_exists(reporter, pack, format_identifier(texture, "png"), context, texture)


def main():
    parser = argparse.ArgumentParser(description="Validate an MTR-Yanyang resource pack offline.")
    parser.add_argument("pack", help="resource pack directory (containing assets/) or .zip file")
    parser.add_argument("--quiet", action="store_true", help="only print errors and the summary")
    args = parser.parse_args()

    try:
        pack = Pack(args.pack)
    except (ValueError, zipfile.BadZipFile) as error:
        print(f"error: {error}", file=sys.stderr)
        sys.exit(2)

    reporter = Reporter(args.quiet)
    manifests = [name for name in pack.iter_names() if name.endswith("/" + MANIFEST_NAME) or name == MANIFEST_NAME]
    pending = [name for name in pack.iter_names() if name.endswith("/" + PENDING_MANIFEST_NAME)]
    legacy_found = False

    for relative_path in manifests:
        namespace = relative_path.split("/")[1] if relative_path.startswith("assets/") else "minecraft"
        context = f"manifest {relative_path}"
        manifest = load_json(reporter, pack, relative_path, context)
        if manifest is None:
            if not pack.exists(relative_path):
                reporter.error(f"{context}: file disappeared while validating")
            continue
        if "custom_trains" in manifest or "custom_signs" in manifest:
            legacy_found = True
            validate_legacy(reporter, pack, manifest, namespace)
        else:
            validate_manifest(reporter, pack, relative_path, manifest)

    for relative_path in pending:
        context = f"pending-migration manifest {relative_path}"
        manifest = load_json(reporter, pack, relative_path, context)
        if manifest is not None:
            validate_legacy(reporter, pack, manifest, "mtr")

    validate_legacy_directories(reporter, pack)

    if not manifests and not pending and not legacy_found:
        reporter.error(f"no {MANIFEST_NAME} found — is this an MTR resource pack?")

    print()
    print(f"checked {args.pack}: {reporter.errors} error(s), {reporter.warnings} warning(s)")
    sys.exit(1 if reporter.errors else 0)


if __name__ == "__main__":
    main()
