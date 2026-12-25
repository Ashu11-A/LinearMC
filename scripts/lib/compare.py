"""usage: compare.py <list before> <list after> <same|any>   lists come from WorldCheck -Dlist; exit 1 when something is missing."""
import sys

def load(path):
	chunks, mobs, items = {}, {}, {}
	for line in open(path):
		p = line.split()
		if p[0] == "ENTITY":
			mobs[p[1]] = (p[2], (p[3], int(p[4]), int(p[5])))
			if p[2] == "minecraft:item":
				name, count = p[6].rsplit("*", 1)
				items[p[1]] = (name, int(count), mobs[p[1]][1])
		else:
			chunks[(p[0], int(p[1]), int(p[2]))] = p[3:]
	return chunks, mobs, items

(old, old_mobs, old_items), (new, new_mobs, new_items) = load(sys.argv[1]), load(sys.argv[2])
far = [k for k in old if -296 <= k[1] <= -289 and -296 <= k[2] <= -289]
changed = [k for k in far if k in new and new[k] != old[k]]
gone_mobs = {u: m for u, m in old_mobs.items() if u not in new_mobs}

# Item stacks that touch become one. That is no loss when the stacks near the place still have every item, and one of them grew.
def merged(u):
	if u not in old_items: return None
	name, count, (folder, x, z) = old_items[u]
	near = lambda items: {i: n for i, (what, n, k) in items.items() if what == name and k[0] == folder and abs(k[1] - x) < 2 and abs(k[2] - z) < 2}
	before, after = near(old_items), near(new_items)
	grew = [i for i, n in after.items() if n > before.get(i, 1)]
	return f"{name}: {sum(before.values())} items before and {sum(after.values())} after, stack {grew[0]} grew" if grew and sum(after.values()) >= sum(before.values()) else None

for u in [u for u in gone_mobs if merged(u)]:
	print("merged item", u, *gone_mobs.pop(u)[1], merged(u))
lost = [k for k in old if k not in new]
moved = [k for k in lost if k[0].endswith("entities") and not any(where == k for _, where in gone_mobs.values())]
bad = [k for k in lost if k not in moved]
for k in moved:
	print("moved out:", *k, "->", *(f"{kind} now in {new_mobs[u][1][1:] if u in new_mobs else 'another stack'}" for u, (kind, where) in old_mobs.items() if where == k))
for k in bad:
	print("BAD lost chunk", *k, *(f"{kind} {u}" for u, (kind, where) in old_mobs.items() if where == k))
for u, (kind, where) in gone_mobs.items():
	print("BAD gone entity", kind, u, *old_items.get(u, ("",))[:2], "was in", *where)
if sys.argv[3] == "same":
	for k in changed:
		print("BAD changed", *k)
print(f"before={len(old)} after={len(new)} lost={len(bad)} emptied_by_moving={len(moved)} entities={len(old_mobs)}->{len(new_mobs)} "
	f"gone_entities={len(gone_mobs)} untouched_area={len(far)} changed_there={len(changed)}")
sys.exit(1 if bad or gone_mobs or not far or (sys.argv[3] == "same" and changed) else 0)
