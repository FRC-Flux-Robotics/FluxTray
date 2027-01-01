# AGENTS.md — FluxTray Standalone Agent Guide (FRC Team 10413)

## 1. Repository Overview & Scope
`FluxTray` (`frc.flux.tray`) is the **standalone zero-dependency Java 17+ (`--release 17`) Driver Station system tray agent, lossless SSH package/config deployer and switcher, post-match log puller, and 14-metric SystemCore/roboRIO watch auditor** for **FRC Team 10413 (FLUX Robotics)**:
- [`README.md`](README.md): Core capabilities, 14 watch metrics table, and CLI commands.
- [`libs/fluxfig-1.0.0.jar`](libs/fluxfig-1.0.0.jar): Bundled `FluxFig` library providing shared `FluxContracts`, `FluxJson`, strict pre-deploy CSV validation (`FluxFig.validateStrict()`), tuning snapshot promotion (`promoteSnapshotToDirectory`), and `system-snapshot.txt` parsing/evaluation (`FluxSystemSnapshot`).
- [`dist/FluxTray.jar`](dist/FluxTray.jar): Self-contained executable fat-jar (`java -jar dist/FluxTray.jar`).
  - **No-argument launch** starts `--tray` consistently (System Tray UI + Google Drive `code/`/`logs/` watcher).
  - **Explicit CLI verbs** (`--pull-logs`, `--deploy`, `--push-configs`, `--switch-stable-config`, `--switch-preset`, `--switch-live-tuning`, `--set-mode`, `--promote-tuning`, `--restore-stable`, `--rollback <1..5>`, `--sync-pending`, `--robot-status`, `--bootstrap-roborio <ROBOT_ID>`, `--hardware-clearance <ROBOT_ID>`, `--inspect-snapshot`, `--self-test`, `--version`, `--help`) are position-independent. Passing flags with 0 verbs, >1 verbs, or unknown flags prints usage to stderr and exits `2`.
  - Default CLI `--pull-logs` writes `match-logs_<yyyy-MM-dd>_<HHmmss>_<ROBOT>.zip` into `./FLUX-10413-Hub/logs/` (overridable via `--hub`, `--dir`, `--file`, or `--out`), preserving robot `run-meta.json` unmodified and writing tray additions to `tray-run-meta.json`.

## 2. Architecture (Ports, Adapters and Contracts)
- **Transport & File Ops:** `RobotTransport` (pure low-level `exec`/`put`/`get` port) &rarr; `SshRobotTransport` (lossless SSH stdin/stdout adapter, zero `scp`, USTAR tar-over-SSH) &rarr; `RobotFileOps` + `RobotHeartbeatGuard` (shared lockout guard-then-act, atomic `.fluxtray.tmp` swap, canonicalized `/U` &amp; `/media/sda1` log probing, fail-closed identity resolution, and `PT-22` recovery-scoped escape hatch for `Restore STABLE` / `--bootstrap-roborio` that unblocks absent/corrupt/stale-`DISABLED` boot crashes while always blocking `ENABLED`/`FMS`).
- **Bootstrap & Laptop Prep:** `RobotBootstrapper` (`--bootstrap-roborio <ROBOT_ID> [--package <stable.fluxpkg.zip>]`) + [`scripts/setup-ct-laptop.ps1`](scripts/setup-ct-laptop.ps1) idempotent Windows Driver Station preflight script.
- **Tray & Pipeline:** `TrayController` (headless single-worker state machine, zero `java.awt` imports) &rarr; `TrayUi` (AWT icon/menu/toasts/single-instance lock honoring `-Dflux.state.dir` / `--state-dir`); `RunPullPipeline` + `RunMetaJson` + `DsLogWindow` + `SyncedLedger`; `DriveWatcher` + `DriveWatcherApplyStep` + `DriveWatcherStateStore`.
- **Parked / Test Isolation:** `ScoutingQrManager` lives under `src/parked/java` and `MockRobotServer` lives under `src/test/java` — neither is packaged into `dist/FluxTray.jar`.

## 3. Safety & Build Standards
1. **Strict `Enabled` / `FMS` Transfer Lockout (`RobotSafetyLockout` & `RobotHeartbeatGuard`):**
   - Never initiate or continue any SSH deploy, config push, mode/preset switch (~5 s JVM restart), rollback, or log pull while the robot is `Enabled` or connected to `FMS`.
2. **Java 17+ Compatible Bytecode (`--release 17`):**
   - Always compile with `javac --release 17 -encoding UTF-8 -Xlint:all,-serial -Werror` so `dist/FluxTray.jar` runs on any Driver Station or pit laptop with WPILib 2026 (JDK 17) or WPILib 2027 (JDK 25).
3. **Verification Commands:**
   ```bash
   ./scripts/build.sh
   java -Djava.awt.headless=true -jar dist/FluxTray.jar --self-test
   ```
