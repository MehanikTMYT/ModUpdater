# Mod Updater (Minecraft 26.1.2, NeoForge)

One jar for client and dedicated server. Players' mods are kept identical to the server they play on.

- **Dedicated server**: the jar switches to serving mode. It publishes the server's client-relevant mods over HTTP
  (`/manifest.json`, `/files/<name>`): everything in `mods/` except `serverOnly`, plus client-only jars placed in
  `modupdater/client-mods/` (minimaps, shaders, EMI...). Joining players are told the endpoint.
- **Client**: on the first join the endpoint is remembered (`serverUrl`) and the chat says if the mods differ. On every
  start the jar syncs **before any other mod is loaded** (FML early mod discovery): new, missing and changed jars are
  downloaded (SHA-256 verified) and swapped in, outdated versions removed, and the game continues with the updated set
  in the same launch. Only the updater's own jar (or a locked file) is swapped after the game exits, by a small helper
  process (`modupdater/applier.jar`, log in `modupdater/apply.log`).

## Install

Put `modupdater-26.1.2-<version>.jar` into `mods/` on the server and on clients. Open TCP `httpPort` (default 25566) on
the server. Players join once (or set `serverUrl` in their config / ship it in the modpack config).

## How the jar is built

FML keeps jars that provide early services out of the game layer, so the shipped jar is the early part
(`src/early`: startup-sync locator + JDK-only core) with the actual game mod (`src/main`) nested at
`META-INF/modupdater/modupdater-mod.jar`. The locator unpacks it to `modupdater/modupdater-mod.jar` and adds it to the
mod list on both sides. Build: `./gradlew bundleJar` → `build/libs/modupdater-26.1.2-<version>.jar`.

## Config (`config/modupdater.json`)

| Key | Side | Default | Meaning |
|---|---|---|---|
| `serverUrl` | client | `""` | Updater endpoint; filled automatically when joining a server with the mod |
| `autoRememberServer` | client | `true` | Remember the endpoint announced by the last server joined |
| `syncOnStartup` | client | `true` | Sync during early startup |
| `mode` | client | `mirror` | `mirror`: exact copy of the server's client set — download/overwrite, and remove every jar the server does not list (except `protectedFiles`). `full`: same, but keeps jars the player added themselves. `additive`: never remove |
| `timeoutSeconds` | client | `10` | Per-request timeout; an unreachable server only delays startup by about this much |
| `protectedFiles` | client | `[]` | Jars never overwritten or removed |
| `serveEnabled` | server | `true` | Serve the mod set |
| `httpPort` | server | `25566` | HTTP port |
| `bindAddress` | server | `0.0.0.0` | Bind address |
| `publicUrl` | server | `""` | Announced URL instead of `http://<address the player joined>:<httpPort>/` (reverse proxy, HTTPS) |
| `serverOnly` | server | `[]` | Server mods not sent to clients (file names or `modid:<id>`) |
| `removeOnClients` | server | `[]` | Extra removal rules sent to clients (file names or `modid:<id>`) |

## Static hosting (optional)

Without a game server, a manifest for any static HTTP(S) folder can be generated:

```
java -jar modupdater-26.1.2-1.0.0.jar <modsDir> <baseUrl> --out manifest.json [--client a.jar] [--server b.jar] [--remove x.jar,modid:y]
```

and `serverUrl` pointed at that folder.

## Notes

- Integrity: every file is checked against the SHA-256 from the manifest. The built-in endpoint is plain HTTP; use
  `publicUrl` with an HTTPS reverse proxy if the network is untrusted.
- By default (`mirror`) the client's mods folder is an exact copy of the server's client set; jars the player adds are
  removed at the next start unless listed in `protectedFiles` (or `mode` is `full`).
