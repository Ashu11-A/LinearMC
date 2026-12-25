# Player order session

This session proves on a real server that a player file is never written before the
chunks around the player. A person has to join, because the bots of LoadGen are not
saved players. It takes about 10 minutes, 5 of them in the game.

## Before

- A Minecraft client of the same version as the server jar (26.3 for both forks).
- A template folder of a server that has started once, with an `eula.txt` that its owner
  accepted. The script never accepts it.
- About 3 GB of free memory, and no other server running.
- The client on the same computer: the server listens only on 127.0.0.1. With
  `online-mode=false` in the template, any account name works.

## Start

```bash
scripts/player-order-session.sh <template-dir> <server jar> 5
```

Wait for the line `>>> Join 127.0.0.1:25585 now`. The script then waits up to 15 minutes
for you.

## In the game

1. Multiplayer, Direct Connection, `127.0.0.1:25585`.
2. The script makes you operator, sets creative mode, gives you 64 nether stars and moves
   you to a glass platform with a chest at 8 201 8. If one of these did not happen, type
   it: `/gamemode creative`, `/give @s nether_star 64`, `/tp @s 6 201 6`.
3. Put all 64 stars in the chest, close it and wait 10 seconds.
4. Take them out, close the chest and wait 10 seconds. Do steps 3 and 4 three times.
5. Leave the stars in the chest. Fly in one direction, as fast as you can, for about 2
   minutes. New terrain is what makes the check real.
6. `/tp @s 6 201 6`, take the stars out and put them back once more.
7. Stay connected until the server stops by itself.

The check counts the stars. Never drop them, never leave them on the cursor, in a crafting
grid or in another chest, and do not take more. Do not log out early: a logout saves
directly and proves nothing about the order.

## Result

| Exit | Meaning |
| --- | --- |
| 0 | PASS |
| 1 | FAIL: `order.txt` in the work folder lists each violation. Keep the folder |
| 3 | INCONCLUSIVE: nobody joined, or no write proved anything. Run it again |

In the report, `fresh_chunk_checks` must be above 0 (step 5 worked), and so must
`conservation_checked` and `with_item_in_chest` (steps 3 and 4 worked).
`scripts/coupled-order-check.py --help` explains the violations.

The work folder has player data. It stays in `proof/`, which git ignores. Delete it when
the result is recorded.
