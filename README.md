# Need's DataTransfer (Paper 26.2)

## Build
Needs JDK 25 and Gradle 9.1 or newer. In this folder run:

    gradle build

The jar is created in `build/libs/`.

## Use (operators and console only)
    /datatransfer <from> <to>
    /datatransfer confirm

Both accounts must have joined the server once. Names or UUIDs work.
Online players are kicked and cannot rejoin until the copy is finished.

## What is copied
| Data | How |
|---|---|
| Inventory, armor, offhand, ender chest, XP, health, hunger, effects, gamemode, location, respawn point | player data file |
| Kills, deaths, playtime and all other vanilla statistics | statistics file |
| Advancements | advancements file |
| Kill streaks and other values | only if stored on the player, in the main scoreboard, or in supported plugin files |
| Homes, money, vaults | per-UUID plugin files, UUID entries in shared YAML/JSON |
| Money from database economies | Vault API |
| Any plugin's SQLite database | player's rows, found by UUID (text or binary) or player-name column |
| Any plugin's MySQL / MariaDB database | same, after you add it under `databases.mysql` |
| LuckPerms ranks and permissions | `lp user <from> clone <to>` |

## Not copied automatically
- H2 databases, other database types and custom binary or encrypted files.
- Database tables that use their own number for each player, unless the database
  declares a foreign key to the player table. The copy cannot know about the link.
- Data stored as one packed value that the plugin encodes itself with the player inside.
- Plugin files where the UUID is only a value (clan member lists, claim owners, etc.).
- Things in the world: placed chests, claims, tamed pets, shops.
- Op status, whitelist and bans.
- A mount of a player who was already offline and logged out while riding it.
  Ask them to dismount first, or the mount can be duplicated.

## Behaviour to know
- The source is not changed, so items and money exist twice afterwards.
  Clear or ban the old account if you are moving a player.
- Vanilla data is made to match the source. Extra plugin files that only the target
  has (not present for the source) are left in place.
- Some plugins keep data in memory and may overwrite edited files. If something
  shows old values, check `report.txt` and fix it with that plugin's own admin commands.

## Databases
- The target's rows are only replaced in tables where the source has rows.
- Every row that mentions the source is copied, including logs and shared records
  (friends, trades, ownership). Use `excluded-tables` for tables you do not want.
- A table that rejects the copy (for example a unique id) is skipped and listed in the report.
- SQLite: the whole database is backed up to `backups/<copy>/databases/` before editing.
- MySQL: there is NO automatic backup. Only the target's old rows are written to
  `old-rows/`, as text. Back up the database yourself first.
- Restart the server after copying. A plugin that keeps data in memory may write
  its old copy back over the new rows, even during shutdown. If that happens,
  use the plugin's own admin commands.

## Undo
Every changed file is saved in `plugins/NeedsDataTransfer/backups/<copy>/files/`,
using the same paths as your server folder. `report.txt` lists files that were
REPLACED (copy the backup back) and CREATED (delete them). Do this with the server
stopped. It also lists old scores, team and balance. LuckPerms changes and other
commands are not in the backup. For SQLite, restore the file from `backups/<copy>/databases/`
(delete any matching `-wal` and `-shm` files first). This undoes every change made to that
database since the copy.

## Before using it on a live server
Test with two throwaway accounts first.
