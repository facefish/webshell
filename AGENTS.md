# AGENTS.md — WebShell

Web SSH operations terminal: browser xterm.js ↔ WebSocket ↔ SSHJ PTY, plus host management, a command library, multi-host batch exec, and asciinema v2 session audit/replay. Single-jar Spring Boot 3.3 app. The v0.2 spec is `docs/webssh-spec.md` (feature IDs F1–F7, security requirements S1–S13, milestones M0–M5; M5/SFTP not implemented). Read the spec before changing protocol, security, or data-model areas.

## Commands

- Build: `mvn package -DskipTests` → `target/webshell.jar`
- Test: `mvn test` (unit tests + context test). Note `SshConnectionServiceIT` matches surefire's `*IT` naming and is NOT run by `mvn test` — run it explicitly with `-Dtest=SshConnectionServiceIT` (2 of its 7 tests fail on this machine even on unmodified HEAD: `execTimeout` is timing-sensitive, `fingerprintMismatchRejected` expects error code HOSTKEY_CHANGED but SSHJ surfaces HOST_UNREACHABLE — pre-existing, not a regression).
- Run: `java -jar target/webshell.jar` or `mvn spring-boot:run` → http://localhost:8080, default `admin / admin123`
- Requires **JDK 21**. `start.bat` / `env.sh` / `test-sshd.bat` prefer a bundled JDK under the parent directory's `.tools/` and fall back to system Java.
- Local SSH target without a real server: run `org.webshell.MiniSshd` (test sources, port 2222, login `test/pw`). Loopback is blocked by the target guard, so add `--webshell.target-guard.allow-loopback=true` when testing against localhost.

## Layout & layering

- `src/main/java/org/webshell/` — `config` (SecurityConfig, AppProperties, WebSocket wiring), `crypto` (credential AES-256-GCM cipher), `domain` (JPA entities), `repo` (Spring Data), `service` (business logic), `ssh` (SSHJ layer: connection, TOFU fingerprints, target AddressGuard), `terminal` (WebSocket handler, session lifecycle/parking, asciinema recorder), `web` (REST controllers under `/api`), `security` (AppUserDetails, self-implemented RFC 6238 TOTP in `TotpUtil`). Keep requests flowing web → service → ssh/repo; don't bypass layers.
- v0.3 additions (spec `docs/webssh-spec-v0.3.md`, M5a/M5b implemented): TOTP two-step login (`/api/login` returns `totpRequired`, then permitAll `/api/login/totp`; pending state is a plain session attribute — never set SecurityContext before the code is verified). Terminal sessions can be PARKED on abnormal WS close (F9: `TerminalManager.parked` map, resume via `?resumeSessionId=`); explicit `{"type":"exit"}` frame terminates instead of parking. Not-null columns added by `ddl-auto: update` must carry a DB `default` in `columnDefinition` (existing-row upgrade fails otherwise).
- `src/main/resources/static/` — frontend, **no build step** (deliberate deviation from the spec's Vue 3 + Vite choice): vanilla ES Modules with xterm.js vendored into `vendor/xterm/`. Do not introduce npm/CDN dependencies. `js/app.js` is the router; each page is a module in `js/views/` exposing `render`/`destroy` (destroy must clean up WebSockets/timers). `js/api.js` wraps fetch with the session cookie and the `X-XSRF-TOKEN` header read from the CSRF cookie — any new non-GET request goes through it. Session replay uses the custom player in `js/playback.js` (second spec deviation; don't add asciinema-player).
- `data/` (gitignored) — runtime H2 DB, master key, session recordings. Never commit or delete.
- `deploy/` — systemd/nginx/Docker files + `DEPLOY.md`.

## Security invariants (spec S-series — do not break)

- Never log terminal content, credentials, key material, or TOTP secrets/recovery codes; keep `com.hierynomus.sshj` at `warn` in `application.yaml`. Recovery codes are stored only as SHA-256 hashes; TOTP secrets are sealed with the same AES-256-GCM cipher as host credentials.
- Host credentials are AES-256-GCM encrypted at rest via `crypto/CredentialCipher`; master key comes from `WEBSHELL_MASTER_KEY` or auto-generated `data/master.key`.
- Host key verification is TOFU (`ssh/FingerprintUtil`): a changed fingerprint must be rejected, not silently accepted.
- `ssh/AddressGuard` blocks loopback/link-local/CGNAT/cloud-metadata/self addresses in `blacklist` mode (SSRF defense). Don't weaken it; use the `allow-loopback` flag for local testing only.
- Auth: session cookie + CSRF (cookie repository `/api/login` and `/api/me` are the only anonymous API routes; `/api/users/**` is ADMIN-only). WebSocket `/ws/terminal` authenticates via handshake interceptor.
- Batch exec uses the SSH exec channel without a TTY — interactive commands (vim, password sudo) hang until timeout. This is documented, expected behavior.

## Conventions & gotchas

- Code comments, UI text, README, and docs are in **Chinese** — keep new comments/UI strings consistent.
- H2 file DB runs in PostgreSQL mode (`jdbc:h2:file:./data/webshell;MODE=PostgreSQL`); PostgreSQL is supported by changing the URL only. Schema evolves via `ddl-auto: update`.
- Runtime config lives in `application.yaml` under `webshell.*`, bound to `config/AppProperties`; most values are overridable by env var/CLI (see README table).
- Deliverable is the fat jar only; there is no lint/format toolchain — match existing code style.
