import hashlib
import json
from pathlib import Path

from PIL import Image


assets = Path(__file__).resolve().parents[1] / 'android/app/src/main/assets'
data = json.loads((assets / 'game_data.json').read_text(encoding='utf-8'))

small_files = set()
all_files = set()
for name, kind in data['types'].items():
    if kind['kind'] == 'sprite':
        sprite_files = {f['file'] for a in kind['anims'].values() for f in a['frames']}
        all_files.update(sprite_files)
        if name == 'p3':
            small_files.update(sprite_files)
    elif kind.get('image'):
        all_files.add(kind['image'])
        if kind['kind'] == 'particles':
            small_files.add(kind['image'])

# Small, frequently-batchable objects keep the original 512x512 atlas.
images = [(name, Image.open(assets / name).convert('RGBA')) for name in small_files]
images.sort(key=lambda item: (-item[1].height, -item[1].width, item[0]))
side = 512
sheet = Image.new('RGBA', (side, side))
regions = {}
x = y = row_height = 0
for name, image in images:
    if x + image.width + 2 > side:
        y += row_height
        x = row_height = 0
    if y + image.height + 2 > side:
        raise RuntimeError('Small-object atlas exceeded 512x512')
    x0, y0 = x + 1, y + 1
    sheet.paste(image, (x0, y0))
    # Extrude a texel to keep linear filtering inside each sprite.
    sheet.paste(image.crop((0, 0, 1, image.height)), (x0 - 1, y0))
    sheet.paste(image.crop((image.width - 1, 0, image.width, image.height)), (x0 + image.width, y0))
    sheet.paste(image.crop((0, 0, image.width, 1)), (x0, y0 - 1))
    sheet.paste(image.crop((0, image.height - 1, image.width, image.height)), (x0, y0 + image.height))
    regions[name] = [x0, y0, image.width, image.height]
    x += image.width + 2
    row_height = max(row_height, image.height + 2)
sheet.save(assets / 'small_objects_atlas.png')


def intersects(a, b):
    return not (b[0] >= a[0] + a[2] or b[0] + b[2] <= a[0] or
                b[1] >= a[1] + a[3] or b[1] + b[3] <= a[1])


def contains(outer, inner):
    return (inner[0] >= outer[0] and inner[1] >= outer[1] and
            inner[0] + inner[2] <= outer[0] + outer[2] and
            inner[1] + inner[3] <= outer[1] + outer[3])


def maxrects_pack(items, width, height):
    """Pack (w,h,key) tuples with a 2 px border; returns key -> (x,y,w,h)."""
    free = [(0, 0, width, height)]
    placements = {}
    for w0, h0, key in sorted(items, key=lambda item: item[0] * item[1], reverse=True):
        w, h = w0 + 2, h0 + 2
        best = None
        best_index = -1
        for i, rect in enumerate(free):
            if w > rect[2] or h > rect[3]:
                continue
            short = min(abs(rect[2] - w), abs(rect[3] - h))
            long = max(abs(rect[2] - w), abs(rect[3] - h))
            score = (short, long, rect[1], rect[0])
            if best is None or score < best:
                best = score
                best_index = i
        if best_index < 0:
            raise RuntimeError(f'Atlas packing failed at {key}')
        rect = free[best_index]
        placed = (rect[0], rect[1], w, h)
        placements[key] = (rect[0] + 1, rect[1] + 1, w0, h0)

        new_free = []
        for fr in free:
            if not intersects(fr, placed):
                new_free.append(fr)
                continue
            if placed[0] > fr[0]:
                new_free.append((fr[0], fr[1], placed[0] - fr[0], fr[3]))
            if placed[0] + placed[2] < fr[0] + fr[2]:
                new_free.append((placed[0] + placed[2], fr[1],
                                 fr[0] + fr[2] - (placed[0] + placed[2]), fr[3]))
            if placed[1] > fr[1]:
                new_free.append((fr[0], fr[1], fr[2], placed[1] - fr[1]))
            if placed[1] + placed[3] < fr[1] + fr[3]:
                new_free.append((fr[0], placed[1] + placed[3], fr[2],
                                 fr[1] + fr[3] - (placed[1] + placed[3])))

        pruned = []
        for candidate in new_free:
            if candidate[2] <= 0 or candidate[3] <= 0:
                continue
            if any(candidate is not other and contains(other, candidate) for other in new_free):
                continue
            pruned.append(candidate)
        free = pruned
    return placements


# Everything except the full-screen background and the small-object atlas goes
# into one large atlas. Distinct frame names whose PNG bytes are identical
# share the same rectangle. On the watch this texture is sampled at half
# resolution by Textures.kt, so a 2048x2048 sheet costs only 4 MiB there while
# collapsing most texture switches into one draw batch.
large_side = 2048
large_sources = {}
aliases = {}
for name in sorted(all_files):
    if name in small_files:
        continue
    source = assets / name
    image = Image.open(source).convert('RGBA')
    if image.width * image.height >= 1_000_000:
        continue  # full-screen background: rarely changes and would dominate the sheet
    digest = hashlib.sha256(source.read_bytes()).hexdigest()
    if digest in large_sources:
        aliases[name] = large_sources[digest][0]
    else:
        large_sources[digest] = (name, image)

pack_items = [(image.width, image.height, name) for name, image in large_sources.values()]
placements = maxrects_pack(pack_items, large_side, large_side)
large_sheet = Image.new('RGBA', (large_side, large_side))
large_regions = {}
for digest, (name, image) in large_sources.items():
    x0, y0, w, h = placements[name]
    large_sheet.paste(image, (x0, y0))
    large_sheet.paste(image.crop((0, 0, 1, h)), (x0 - 1, y0))
    large_sheet.paste(image.crop((w - 1, 0, w, h)), (x0 + w, y0))
    large_sheet.paste(image.crop((0, 0, w, 1)), (x0, y0 - 1))
    large_sheet.paste(image.crop((0, h - 1, w, h)), (x0, y0 + h))
    large_regions[name] = [x0, y0, w, h]
for alias, canonical in aliases.items():
    large_regions[alias] = large_regions[canonical]
large_sheet.save(assets / 'large_objects_atlas.png', optimize=True)

(assets / 'render_atlas.json').write_text(json.dumps({
    'file': 'small_objects_atlas.png',
    'size': side,
    'regions': regions,
    'largeFile': 'large_objects_atlas.png',
    'largeSize': large_side,
    'largeRegions': large_regions,
}, ensure_ascii=True, separators=(',', ':')), encoding='utf-8')
print(f'Packed {len(regions)} small images into {side}x{side}: 1 MiB RGBA texture')
print(f'Packed {len(large_sources)} unique large images ({len(large_regions)} names) into '
      f'{large_side}x{large_side}: 16 MiB RGBA texture')
