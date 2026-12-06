# Offline Resource Pack Validation

> `tools/validate_resource_pack.py` checks an MTR-Yanyang resource pack without starting
> Minecraft, catching before distribution the problems the mod currently absorbs through
> runtime fault tolerance (missing textures skipped with a log line, malformed OBJ faces
> silently dropped, model properties parts silently skipped).

## Usage

```bash
python3 tools/validate_resource_pack.py <pack-directory-or-zip> [--quiet]
```

- The pack is a directory containing `assets/` (the same layout the game loads) or a
  `.zip` with that layout inside.
- Exit codes: `0` no errors (warnings allowed), `1` errors found, `2` usage/input error —
  usable as a CI step for resource pack repositories.
- `--quiet` hides warnings and prints only errors plus the summary.

## What is checked

**Manifest references** (`assets/<namespace>/mtr_custom_resources.json`, all namespaces
merged like the game does; the legacy `custom_trains` / `custom_signs` manifest form and
the `mtrsteamloco` `rails/` / `eyecandies/` directories are also supported):

- every `modelResource` (`.obj` / `.bbmodel`), `textureResource`,
  `modelPropertiesResource` and `positionDefinitionsResource` resolves to an existing
  file, using the exact identifier mapping the mod applies
  (`CustomResourceTools#formatIdentifier`: lower-case, sanitised segments, truncation at
  the first `.`, extension replaced, namespace defaulting to `minecraft` when omitted —
  a common pack mistake is referencing `textures/...` without a namespace and placing
  the file under `assets/mtr/` instead of `assets/minecraft/`);
- duplicate ids per resource type (the loader keeps only the last entry);
- unknown model extensions (`.obj` / `.bbmodel` only).

**Indirect texture references**:

- OBJ `mtllib` -> `.mtl` -> `map_Kd` per material, including the MTL option-flag tokens
  the runtime parser skips;
- the twelve gangway / barrier panel textures of a vehicle model properties file
  (the runtime drops the panel and logs once when one is missing).

**OBJ structure** (mirroring the loader's behaviour):

- face indices outside the vertex range — the whole model fails to parse and renders
  empty;
- faces with fewer than 3 vertices — silently dropped by the loader;
- mixed face sizes and n-gons — fan-triangulated at load; reported so non-planar
  n-gons can be checked.

All OBJ models render in `TRIANGLES` mode and are replayed as degenerate quads by the
multi-instance batching (see `docs/PERFORMANCE.md`); Blockbench models render in
`QUADS`. A `.obj` file containing Blockbench JSON (or vice versa) fails to parse — the
extension decides the parser, not the content.

**Model properties cross-references** (the runtime skips mismatches silently):

- `parts[].names` must exist as OBJ `g` group names or Blockbench outliner names in the
  referenced model;
- `parts[].positionDefinitions` must exist in the referenced position definitions file.

**Blockbench structure**: the model must be valid JSON with `resolution` and `elements`.

## Example

```
ERROR   rail "default_3d": missing file assets/mtr/textures/block/white.png (referenced as "mtr:textures/block/white")
ERROR   rail "tunnel": OBJ assets/mtr/models/rail/tunnel.obj has face indices outside the vertex range — the runtime loader rejects the whole model and it renders empty
warning vehicle "c_train": model properties part "body" references group "bogy" which does not exist in the model — the part is skipped silently at runtime

checked my-pack: 2 error(s), 1 warning(s)
```
