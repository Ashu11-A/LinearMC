"""usage: yaml-set.py <file> <dotted.key> <value>  -> sets one key of a block-style YAML file, adding it if absent."""
import sys

path, keys, value = sys.argv[1], sys.argv[2].split('.'), sys.argv[3]
lines = open(path, encoding='utf-8').read().split('\n')


def indent(line):
    return len(line) - len(line.lstrip(' '))


def is_key(line):
    return line.strip() and not line.lstrip().startswith(('#', '-'))


start, end, parent = 0, len(lines), -1
for depth, key in enumerate(keys):
    child = next((indent(l) for l in lines[start:end] if is_key(l) and indent(l) > parent), parent + 2 if parent >= 0 else 0)
    at = next((i for i in range(start, end) if is_key(lines[i]) and indent(lines[i]) == child
               and lines[i].split(':')[0].strip().strip('"\'') == key), None)
    last = depth == len(keys) - 1
    if at is None:
        rest = keys[depth:]
        lines[start:start] = [' ' * (child + 2 * n) + k + ':' + (' ' + value if n == len(rest) - 1 else '') for n, k in enumerate(rest)]
        break
    if last:
        lines[at] = ' ' * child + key + ': ' + value
        break
    start = at + 1
    end = next((i for i in range(start, end) if is_key(lines[i]) and indent(lines[i]) <= child), end)
    parent = child
open(path, 'w', encoding='utf-8').write('\n'.join(lines))
print('set %s=%s in %s' % ('.'.join(keys), value, path))
