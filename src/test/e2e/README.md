# Real Paper EcoJobs menu tests

GitHub runs this suite separately from JVM and MySQL integration tests. It starts
empty Redis 7.4 on localhost:6385 and MySQL 8.4 on localhost:33306, builds the pinned upstream EcoJobs
source, then runs `bash ../arc-core/.github/actions/paper-e2e/run.sh build/plugwright --shared-client plugwrightTest` with Java 25. Paper binds to
localhost:25565 and uses disposable world/plugin data.

Before Paper starts, CI seeds a non-empty `spawn` glyph catalog in disposable
Redis and refreshes its publication timestamp every 30 seconds until the E2E
process exits. ARC's 120-second lease therefore remains valid throughout this
suite; the production fail-closed chat guard is still active.

The suite opens the ArcEcoJobs inventory, selects the job catalog, verifies the
real Miner entry and its level lore, and opens the profession card. It also runs
the real EcoJobs kill trigger through a disposable slayer fixture: the support
plugin registers an in-memory eco AFK provider, joins the test player to the
job, reports XP and Vault balance, and spawns one-hit entities for real
mineflayer melee kills. The fixture covers AFK denial, moving valid kills,
stationary cooldown timing, spawner metadata and passive-entity exclusions.
The fixture writes the complete runtime-owned catalog used by the E2E server:
the twelve jobs mirrored from the ops catalog (`beekeeper`, `builder`,
`enchanter`, `explorer`, `farmer`, `fisherman`, `lumberjack`, `machinist`, `miner`,
`slayer`, `smelter`, and `toolsmith`). Every XP gain method and every
`give_money` effect carries its job-specific pre-action work gate, so startup
validation cannot fall back to an unguarded bundled default. The disposable
slayer fixture adds the real entity filters used by this test. Its AFK
provider, command and jar exist only under `src/test/e2e/support`; no production
plugin or server data is changed.

The explorer scenario enables the real MySQL discovery ledger and uses native
EcoJobs XP and Vault payouts. Players cross a chunk boundary by walking; a
teleport alone earns nothing. Revisiting both discovered chunks and reconnecting
cannot repeat the reward. Six distinct players enter the same target chunk:
the first five receive the existing rank-scaled XP and 1.50/1.20/0.90/0.60/0.15
coin payments; the sixth receives neither. CI also reads the actual discovery
table and requires exactly five APPLIED target-chunk records. The support
plugin only joins/reset-prepares a job and reads its public state; it does not
dispatch discovery events or issue these rewards.

Dependencies are actual plugins: eco/EcoJobs/libreforge 2026.50, LuckPerms
5.5.71, PlaceholderAPI 2.12.3, Vault 1.7.3 and RedisEconomy 4.5.12. The fixture
economy starts with zero balances. The shared Paper E2E action verifies and
stages Paper 26.3 and the ARC providers in `build/paper-e2e/`.
Plugwright 2.0.4 and Node 22.14.0 drive a native 26.3 client (protocol 777), and CI
rejects npm lockfile changes.

## Upstream runtime packaging

CI verifies the checksum of the Modrinth eco 2026.50 distribution with the
Paper 26.3 proxy. The [pinned EcoJobs source](https://github.com/Auxilor/EcoJobs/tree/b1045dd7b0c4e125832d72f49347508506de3238)
builds the runtime with `libreforgeJar -x :clean` on a fresh checkout. The root
`clean` can delete the relocated libreforge before packaging. The output is
`bin/EcoJobs v2026.50.jar` and includes its relocated loader and nested
`libreforge-2026.50-shadow.jar`. CI checks the nested entry before staging it.
Public Maven provides the API JAR for compilation.

For a local run, prepare empty disposable Redis on localhost:6385 and MySQL on
localhost:33306 (database/user `arcecojobs_e2e`, password `arcecojobs-e2e`)
and stage the verified inputs and Node preload as in the workflow. Build the
same upstream source:

```bash
git clone https://github.com/Auxilor/EcoJobs.git e2e-ecojobs
git -C e2e-ecojobs checkout --detach b1045dd7b0c4e125832d72f49347508506de3238
cd e2e-ecojobs
./gradlew --no-daemon libreforgeJar -x :clean
cd ..
(
  set -e
  python3 src/test/e2e/fixtures/refresh-chat-glyph-catalog.py --once
  python3 src/test/e2e/fixtures/refresh-chat-glyph-catalog.py --heartbeat &
  glyph_heartbeat_pid=$!
  trap 'kill "$glyph_heartbeat_pid" 2>/dev/null || true' EXIT
  bash ../arc-core/.github/actions/paper-e2e/run.sh build/plugwright --shared-client plugwrightTest
)
```

An already built upstream distribution can be supplied with
`-Pe2eEcoJobsJar=/absolute/path/to/runtime.jar`. Do not point fixtures at shared
Redis or a live server. Runner output, Paper logs and crash reports are retained
as GitHub artifacts even when tests fail.


## Paired ARC work-time check

CI verifies the published ARC, ArcCore, RedisEconomy 4.5.12 and Citizens
2.0.45-b4287 runtime JARs. Citizens provides the NPC events used by the full ARC
profile. The generated
support config requires ARC telemetry for the paired scenario. CI retains the
tested plugin JARs and their checksums. Local paths can be supplied with
`-Pe2eArcJar=/absolute/path/to/ARC.jar`,
`-Pe2eArcCoreJar=/absolute/path/to/ArcCore.jar`, and
`-Pe2eRedisEconomyJar=/absolute/path/to/rediseconomy-4.5.12.jar`.

The paired scenario opens menus and evaluates placeholders, then makes real
melee kills under the native EcoJobs filters. Its fixture pays money every third
accepted kill while XP arrives on each; ARC must observe both earlier actions.
Spawner/passive targets and AFK actions cannot increase time or observations.
After AFK, the first observation has zero duration and the next starts adding
time. Aggregate expectations use deltas so earlier test players cannot satisfy
the assertions. The fixture rates are test-only; production rates are unchanged.
