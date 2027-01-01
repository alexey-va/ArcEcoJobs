# ArcEcoJobs

Native Paper dialogs are the default for `/arcjobs` and `/ajobs`.
With `commands.intercept-ecojobs-root` enabled, `/job`, `/jobs`, `/ecojobs`,
their `ecojobs:` forms and `/jobs <profession>` open the same board.
EcoJobs still processes join, leave and administrative subcommands.
All existing views share the same data and actions with the original inventory menu.
Use `/arcjobs inventory` for that fallback, `/arcjobs dialog` to open a dialog explicitly,
or set `gui.presentation: inventory` and reload to change the server default.
The native jobs board opens each profession directly in three columns for catalogs of up to 12 jobs.
Larger catalogs keep the paged list. Free jobs can be selected from the job card.
Joining a paid job and leaving any job require a second screen with the current terms.

`/arcjobs boost list` shows the player's own boosts, including for staff with player access.
`/arcjobs boost list <player>` retains the administrative permission checks.
`/arcjobs shop` opens the shop directly. The native shop shows coins and tokens together.
Each section compares durations of one income and XP boost. Unaffordable
prices are red. A voucher is charged only after the player confirms the
displayed price. See the [catalog assessment](docs/economy-boosts-20261224.md).

ArcFarms can read `ArcEcoJobsPlugin.jobBoosts(UUID, String)` on the server
thread. A loaded LuckPerms user returns a `long[]` with money and XP factors
(100 is 1×), then their expiry times in epoch milliseconds (0 for no boost).
Missing users and an unready plugin return null. The read never loads storage.

The native footer returns to the previous screen or closes a direct entry.
Dialogs follow ARC's Escape preference (`arc-menu-escape`). Navigation preserves
the selected presentation. A fresh root command uses the configured default.
Missing locale entries fall back to bundled translations without rewriting overrides.

EcoJobs owns profession progression. ArcEcoJobs adds the player and admin
menus, global rankings, and LuckPerms-backed XP/money boosts.
[Gradle](build.gradle.kts) compiles against the EcoJobs 2026.33 API. The
[Paper 26.3 reward tests](.github/workflows/e2e.yml) use EcoJobs 2026.50.

Fast developer package build:

```bash
./gradlew shadowJar
```

For a focused change, run the relevant unit test explicitly, for example
`./gradlew test --tests 'ru.ruscrafting.ecojobs.paper.JobsCommandTest' shadowJar`.
Full verification is opt-in with `./gradlew clean check shadowJar`.
For the production JAR, use `build/libs/ArcEcoJobs-<version>.jar` with the
exact project version in [build.gradle.kts](build.gradle.kts).
The same file pins the public arc-core
dependencies for production and tests. Pass
`-ParcCoreDir=/absolute/path/to/arc-core` only when intentionally testing an
unpublished local core checkout. GitHub CI additionally runs `integrationTest`
against a disposable MySQL 8.0.46 service to prove concurrent redemption,
discovery ordering, migration replay, and idempotent hourly aggregation.

## Menu configuration

Every inventory is described under `gui.layouts` in `config.yml`. `rows`, fixed
`elements`, paged `regions`, background material, button materials and optional
`custom-model-data` can be changed without recompiling. Code refers only to
semantic IDs such as `profile`, `action`, `content`, `back`, `previous` and
`next`. Reload validates the complete candidate for missing elements, invalid
slots, overlaps and minimum region capacity, then activates it atomically and
closes inventories from the previous generation.

Names and lore are MiniMessage templates under `menu.*` in `lang/ru.yml` and
`lang/en.yml`. Runtime values are injected as safe Adventure components, so a
player or job name cannot smuggle formatting tags into the template. The two
locales must expose the same keys, row counts and tag counts. Main lore tag
groups are:

| Surface | Available value/block tags |
|---|---|
| profile and catalog | `<player>`, `<active>`, `<limit>`, `<level>`, `<max>`, `<state>`, `<workers>`, `<description>` |
| job card | `<job>`, `<xp>`, `<required>`, `<progress>`, `<rank>`, `<free>`, `<xp_multiplier>`, `<money_multiplier>` |
| level scale | `<level>`, `<required>`, `<status>`, standalone `<rewards>` block |
| earnings | `<date>`, `<from>`, `<to>`, `<money>`, `<xp>`, `<today_money>`, `<today_xp>`, `<hour_money>`, `<hour_xp>`, `<week_money>`, `<week_xp>` |
| leaderboard | `<job>`, `<rank>`, `<rank_color>`, `<player>`, `<level>`, `<xp>` |
| boosts and admin | `<type>`, `<multiplier>`, `<duration>`, `<jobs>`, `<instance>`, `<count>`, `<ecojobs>`, `<luckperms>`, `<papi>`, `<money>`, `<action>`, `<state>` |

Formatting tags such as gradients, colors and decorations can be combined with
value tags freely. A block tag on its own lore row expands to any number of
components; this is how the rewards list stays fully template-driven.

The three MySQL contours share `arc-core-sql` connection validation, Hikari
lifecycle, bounded executors, and checksum-protected migrations. Voucher
redemption keeps a separate core-managed completion executor because its
advisory locks retain JDBC sessions across the LuckPerms write; this prevents
pool exhaustion from starving the acknowledgement that releases capacity.

## Fishing and manual production

Install ArcEcoJobs 0.1.63 with both job files and ArcFishing 0.1.5 in the same
normal server start. Deploy the corresponding ArcEcoJobs locales and the axe
and anvil font providers first. Startup checks that XP and money each use the
single custom trigger for their job. Do not retain native catch payments.
Use the normal EcoJobs filters, level scaling and boost placeholders.

* `fisherman` uses `custom_arcecojobs_fish_caught`. An uncancelled native item
  catch and ArcFishing's successful inventory grant both supply the original
  hook UUID and experience. A cancelled event, lost fight, rejected inventory
  grant or journal retry must not pay. For 2 hook XP, expect 40 job XP and
  3 coins at level 1 without boosts.
* `machinist` uses `custom_arcecojobs_pylon_work`. Enable `pylon-credit: manual`
  only on Survival. The Spawn museum has Pylon but pays nothing. The profession
  stays visible on both servers. A completed operation gives 4 job XP and
  1.5 coins at level 1. One three-second cooldown per player covers every station
  and crafting take, including shift-clicks. Rebar and Pylon are optional.

Pylon 0.46 and Rebar 0.48 use post-craft item identity and keyed recipes.
Reversible packing, metal pipe remelting and anonymous automatic production
are excluded. A generic machine or crude alloy furnace must be idle and empty
when a single operator starts loading it. Splitting a stack into manual deposits
is allowed. The first matching production pays once, even if the remaining
materials keep the machine running. Removing output, sharing input, rejoining
before completion, leaving the job, dying or changing worlds cannot claim it.

Manual stations use operation-specific completion checks for assembly, pressing,
grinding, forging, both hand drills, purification, shimmering, mixing, brick
moulding, the hydraulic saw, non-circular pipe bending and selected crucible
recipes. An interface click alone never proves work. Keep stations without a
reliable operator or result outside the paying set. Test a real machine with a
native client alongside an automatic control before extending the set.

## Explorer job

ArcEcoJobs supplies the anti-abuse discovery boundary for EcoJobs' `explorer`
job. EcoJobs 2026.33 exposes ordinary chunk-change and custom triggers, but it
does not remember which players discovered a chunk. ArcEcoJobs records up to
five different active explorers per world UUID and chunk in MySQL, assigns
their rank transactionally across server nodes, and dispatches the
`custom_arcecojobs_discover_chunk` trigger. The trigger value preserves the old
Jobs XP curve (`1.0`, `1.0`, `0.8`, `0.5`, or `0.1`); its alternate value
preserves the money curve (`1.0`, `0.8`, `0.6`, `0.4`, or `0.1`).

Teleportation, creative/spectator movement, and ordinary flight do not count;
Elytra gliding remains eligible like it was in Jobs. A player cannot earn twice
from the same chunk, and a claimed discovery is never retried automatically
after an uncertain reward outcome. This deliberately prefers a possible missed
reward over a duplicate monetary payout. The feature requires
`exploration.enabled: true` and the shared MySQL profile under
`redemptions.mysql`.

The job definition is tracked for spawn, survival, and the isolated lab.
Production enables exploration on both gameplay nodes and shares one MySQL
ledger, so a chunk keeps the same five discovery ranks across the network.
The discovery migration stays within the provisioned least-privilege grant set
and does not require MySQL `REFERENCES`.

Read-only lab GUI acceptance:

```bash
cd ../scripts/player-bot
npm run qa:arcecojobs
ARC_ECOJOBS_QA_LOCALE=en_US npm run qa:arcecojobs
ARC_ECOJOBS_QA_ROLE=player npm run qa:arcecojobs
ARC_ECOJOBS_QA_ALLOW_MUTATIONS=true npm run qa:arcecojobs:vouchers
```

The scenario uses only `/jobs` and fixed read-only menu routes. It never joins
or leaves a job, grants a voucher, clicks a voucher preset, or changes
LuckPerms. The default admin run validates the reload control without clicking
it. The preset view verifies all nine distinct vanilla voucher previews. A
lab-only mutation run can explicitly include reload and a check of ranking
availability with `ARC_ECOJOBS_QA_ALLOW_MUTATIONS=true`. The admin run covers every
screen and both pages of the 50-level scale; player mode additionally proves
that the management entry stays hidden.

The separate voucher smoke is mutation-gated and lab-only. It gives two
30-minute XP vouchers to the disposable QA player, activates both while looking
into the air, verifies a one-hour total, rejects a money voucher without
spending it, then revokes the boost and clears the QA inventory.

The explorer reward smoke is likewise hard-gated to the public isolated lab
and its disposable OP QA identities:

```bash
npm run qa:arcecojobs:explorer
```

It joins `explorer`, moves the QA actor across multiple chunk boundaries, and
requires a positive isolated-currency delta. Because it changes QA player and
economy state, run it only under the current mutation authorization boundary.

## Money integration

Every EcoJobs `give_money.args.amount` expression for job `<id>` must multiply
its original expression by:

```text
%arcecojobs_boost_<id>_money_multiplier% * %arcecojobs_earnings_<id>_money_marker%
```

The boost placeholder returns a plain number such as `1.5`. The earnings marker
always returns `1`, carries the exact job into the immediately following Vault
deposit, and records the provider-confirmed amount only after that deposit is
accepted. XP boosts and earned XP are observed independently through
`PlayerJobExpGainEvent`.

## Earnings history

Each job card shows the player's money and XP earned today, during the current
hour, and across the last seven calendar days. The native history lists days
with money or XP and opens their active hours in the reporting time zone.
The inventory view retains the full calendar and all 24 hourly buckets.
This personal report starts when the feature is deployed. Use the economy
ledger for reconciliation.

Events are combined into one in-memory bucket per player, job, and UTC hour,
then written to the shared MySQL database every 10 seconds on a dedicated
single-thread pool. Batch IDs make retries idempotent across uncertain commit
outcomes. GUI reads wait for the active and buffered batches without chasing
new events indefinitely. The short-lived report cache retains at most 4096
player/job pairs; an older concurrent read cannot replace a newer snapshot.
Production retains 30
days, prunes older buckets every six hours, and caps the pending buffer at 4096
unique buckets. If analytics storage is unavailable, jobs and Vault payouts
continue while the GUI reports that history is temporarily unavailable.

Schema migration 6 widens hourly money and XP totals to `DECIMAL(65,6)` so
summing individually valid events does not overflow the original columns.
The per-event limit remains 18 integer digits. Migration 4 and its checksum
remain unchanged, and version 5 continues to belong to voucher storage.
MySQL 8.0 supports this precision for [exact decimal arithmetic](https://dev.mysql.com/doc/refman/8.0/en/precision-math-decimal-characteristics.html).

## Voucher safety

The first start creates `plugins/ArcEcoJobs/secret.key`. The file is a
newline-terminated Base64 encoding of at least 32 random bytes; do not write
raw binary key bytes to it. Keep it private and back it up with the runtime
secrets. Every ArcEcoJobs node that accepts the same vouchers must receive the
same file through the secret workflow. Losing or replacing it invalidates all
previously issued voucher items. New vouchers use bearer format v3 and can be
transferred freely. Correctly signed v1 and v2 items remain compatible; the v2
recipient field is verified as part of its historical signature but no longer
restricts who can redeem the item.

Replay protection is global rather than player-bound. Core's single MySQL
table `arc_one_time_uses` owns the permanent unique claim under purpose
`arcecojobs.voucher`; the former `arcecojobs_voucher_redemptions` table is
compatibility-import input only. LuckPerms continues to own the actual boost
and keeps a deterministic per-player application marker for crash
reconciliation. A redemption moves from `CLAIMED` to `COMMITTED` only after
LuckPerms saves. If the final MySQL acknowledgement is lost, retry detects the
LuckPerms marker and completes the same claim without issuing a second boost.
Committed rows must never be expired or purged. A MySQL named lock serializes
the same voucher across nodes while LuckPerms is being updated; an uncertain
pending claim remains reserved to its
first redeemer for safe retry. Every pending claim for a signed v1/v2 item also
searches LuckPerms for a historical use marker, including after a failed MySQL
acknowledgement, so a voucher redeemed before this ledger existed cannot
become usable again after transfer.

Provision the dedicated least-privilege production account interactively with
`../scripts/provision-arcecojobs-mysql`, then commit and deploy both reviewed
runtime configs. Without an enabled, reachable ledger, voucher redemption
fails closed and the item is not consumed.

Voucher configuration supports Bukkit persistent data, which is the stable
namespaced NBT surface; arbitrary raw NBT
is deliberately unsupported because it is version-sensitive and could replace
the plugin's signed fields.

A signed voucher activates on right-click in air or on a block. ArcEcoJobs also
cancels vanilla item consumption and projectile launch as a compatibility
fallback for previously issued bottle-shaped vouchers. Matching boosts (same
type, multiplier, job scope and skill effect) add their remaining durations and are saved as
one LuckPerms instance. A different type or effect is rejected without spending
the voucher. `boosts.maximum-stacked-duration` bounds the accumulated duration.

The three Constellation of Mastery vouchers (`xp-20-3d`, `xp-20-7d`, `xp-20-14d`)
with global 2× job XP also give 2× gameplay skill XP. Adapt must register
`arcecojobs.mastery.skillxp` with a 2.0 multiplier and stacking disabled.
Both temporary permissions share the same expiry, LuckPerms save and revocation.
Never assign the skill node to a group. Existing signed items keep their original
identity. Previously active job boosts have no preset information and finish
with their original job-only effect.

## Leaderboard consistency

Rankings refresh on startup, after a successful reload and every five minutes
(`leaderboards.cache-seconds`, default 300). The menu reads only the last
completed snapshot. An unchanged page stays open without a redraw. If a
refresh fails, the last result remains available until the next scheduled
attempt. A failed individual profile keeps its previous scores when available.

The ranking worker uses Eco's public profile API. Eco 2026.33
caches profile values after their first read, so an offline player's progress
written on another server can remain stale on a node that already cached that
profile. Cache invalidation in ArcEcoJobs cannot force a fresh public Eco read.
A fully fresh network leaderboard requires a supported bulk/fresh snapshot API
from EcoJobs or a separately designed event-fed aggregate; do not bypass this
boundary with reflection or direct reads from EcoJobs storage.

Offline previews of composed dialog states (after running the tests):

```bash
python3 -B scripts/render-dialog-preview --ops-root /path/to/ruscrafting-ops
```

### Administrative dialogs

`/arcjobs admin`, the Management button in the jobs dialog, and administrative
player subcommands open native Paper dialogs. `/arcjobs help` also opens this
panel for administrators; console command output remains textual.
The panel and `/arcjobs admin` in the local console show the loaded preset count
and shop state. Console hints respect individual action permissions.
Only the local console can run `/arcjobs debug` (also `/ajobs debug`).
It reports startup, ledger, purchase, discovery, earnings and protection
state from memory. A dash means no reading is available. The separate
`diagnose` operation keeps its existing permission and integration checks.
The panel shows only permitted actions: preset inspection, held-voucher
inspection, voucher issuance (including optional overrides), active player
boosts, direct grants/revocation, diagnostics, and addon reload.
Issuance, grants, revocation and reload require a confirmation screen. Results
and validation errors stay in the dialog; Back retains submitted form values.
Escape follows ARC's `arc-menu-escape` preference; Back is the default and an explicit
`close` value closes to the game. Closing or switching back to
player menus prevents late operation results from reopening the old screen.
All operations reuse the same permission checks and validators as console
commands. Grid buttons use the same width, including Close when Escape means Back.

Native dialogs share ArcCore navigation history with the server main menu. Direct
commands start a new flow; Back restores fresh menu data, while forms retain
their draft. Only an explicit `arc-menu-escape=close` overrides history.
Loading and result pages share a visit and dismissed requests cannot reopen it.
The native layout uses a muted history footer and the shared warm palette;
`inventory` remains an explicit fallback.

## Optional profession-time telemetry

`ArcJobWorkObserver` forwards non-cancelled, positive finite
`PlayerJobExpGainEvent` observations to ARC, independently of the optional
hourly earnings store. `ArcJobWorkTelemetry` resolves the optional static API;
missing or older ARC versions never prevent native XP or money payments.
The observer breaks continuity on AFK, blocked rewards, world change, job leave,
logout and shutdown. AFK status is sampled every 20 ticks through the plugin's
existing lifecycle scope; an unavailable AFK provider suppresses observations.

ARC owns the bounded interval clock, pseudonymous daily persistence, network
transport and period reset. See its canonical
[telemetry contract](https://github.com/alexey-va/ARC/blob/65ec2606c974cfc4802b03606b8b3d69e78ae201/docs/knowledge/arc-external-product-telemetry.md).
The result is an accepted XP-event interval proxy, not exact human working time.
Native counter events include actions between every-N money payments; external
API XP grants can also produce the event. No price, multiplier, payout rule or
player balance is changed by observation.

Focused consumer check: `./gradlew test --tests '*ArcJobWorkObserverTest'`.
