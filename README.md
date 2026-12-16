# OBELISK Economy 1.0.0 (build project)

Standalone Paper plugin for EcoShards (ES). No Vault or EssentialsX dependency.

## Build
Requires JDK 25 and internet access to Maven Central and the PaperMC Maven repository.

```bash
gradle build
```

The plugin jar will be at `build/libs/OBELISKEconomy-1.0.0.jar`.

## Commands
- `/balance` (`/bal`, `/money`)
- `/pay <player> <amount>` — 1% fee rounded up, credited to Central Bank treasury
- `/es deposit <amount>` — deposits OBELISK-issued, uniquely serialised Echo Shards
- `/es withdraw <amount>` — withdraws one unique Echo Shard per ES
- `/es treasury`
- `/es history`
- `/es admin <set|add|remove> <player> <amount>`

Permission: `obelisk.admin` (default OP).

## Important behaviour
- New players receive 500 ES when first checking balance or using economy commands.
- Treasury initializes to 500,000 ES on first startup.
- Only Echo Shards issued by this plugin are valid; ordinary Echo Shards are not currency.
- Each token has a UUID serial recorded in SQLite. A serial can be redeemed only once; copied tokens cannot both be redeemed.
- Tokens are individually serialized, so they do not stack. Withdrawals are limited to 36 ES per transaction because each uniquely numbered token occupies its own inventory slot.
- Database: `plugins/OBELISKEconomy/economy.db`.

## Important first-version limitations
This is an initial implementation, not yet tested on a live server. It currently requires the recipient of `/pay` to be online. Netherite exchange, player GUI, bank NPC integration, and treasury admin adjustment are not included yet. Test on a copy/test server before using on the public server.

## Build using GitHub Actions (no local Java setup)
1. Upload the contents of this folder to a GitHub repository on the `main` branch.
2. Open the repository's **Actions** tab and run **Build OBELISK Economy** (or push to `main`).
3. Open the completed workflow run and download the `OBELISKEconomy-1.0.0` artifact. It contains the `.jar`.
