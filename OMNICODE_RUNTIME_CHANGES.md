# OmniCode AI runtime changes (4.1.0 source patch)

## Bundled AI tools
- GitHub Actions installs OmniRoute 3.8.54 and OpenCode CLI in a Linux ARM64 runner.
- The install scripts are enabled so OpenCode's platform-specific ARM64 CLI is installed during CI.
- The resulting `ai_node_bundle.tar.gz` is attached to the APK as an asset.
- App runtime extracts the bundle into Ubuntu `/usr/lib/node_modules` and verifies both CLIs.
- Runtime no longer runs `npm install -g omniroute` or `npm install -g opencode-ai` as a fallback. If the APK bundle is missing or invalid, setup fails clearly rather than trying to install AI packages on the phone.

## Background runtime
- Added `RuntimeForegroundService` with Android foreground notification and Start/Stop actions.
- Home and Runtime screens start/stop the service, which manages Ubuntu setup, OmniRoute and OpenCode.
- Activity and service use a single `RuntimeManagerProvider` manager instance.
- Service is declared as `specialUse` foreground service with its subtype and Android 13+ notification permission.

## Reliability changes
- Ubuntu readiness requires the complete `.stack_verified_v6` marker and package files; rootfs alone is no longer marked fully ready.
- OmniRoute/OpenCode package and CLI files are checked before setup is marked successful.
- OpenCode startup checks port 4096 and process exit instead of immediately reporting Running.
- OpenCode and OmniRoute launch commands no longer contain npm-install fallback logic.
- Coding-agent progress callbacks are dispatched on the Main dispatcher.
- Workspace listing, reading, writing and deleting are moved off the UI thread; file editor limits reads to 2 MiB and protects paths inside workspace.
- GitHub push flow checks whether remote `main` exists, fetches/merges it before push, and never force-pushes.
- Version bumped to 4.1.0 / versionCode 5.

## First run
The APK includes OmniRoute/OpenCode, but the app still needs a first-run Ubuntu/PRoot setup and base Node.js/tools setup. Press **Prepare & Start Background AI Runtime** once while online. This is not a separate OmniRoute/OpenCode installation step.

## Build note
The workflow builds the AI bundle on `ubuntu-24.04-arm` and the APK on `ubuntu-latest`. The bundle job verifies both CLI commands on ARM64 Linux. Android device runtime behavior still needs testing on the actual phone; CI build success alone does not prove PRoot works on every Android 16/OEM build.

## Agent upgrade (5.1.0)
- Agent screen rewritten: live streaming of OpenCode JSON events (`opencode run --format json`) with tool-call activity, elapsed timer and a Stop button.
- Session continuity: the OpenCode session id is stored and reused, so follow-up messages keep context. "New chat" (+) starts a fresh session. Chat history is persisted across app restarts.
- Plan / Build mode toggle (`--agent plan` for planning without edits).
- Model/combo picker with presets (auto/best-coding, auto/best-free, Gemini Pro Tools, Kimi K3.1 Pro, Nemotron Ultra, GPT-OSS 120B, OpenRouter Free); all presets are registered in the generated OpenCode config so per-run `-m` switching works. Same presets appear as chips on the OmniRoute screen.
- Git checkpoint before Build runs (when the workspace is a git repo) plus a changed-files card and one-tap Revert to the checkpoint.
- Markdown rendering for agent replies (headings, bold/italic, lists, code blocks with copy button), quick-prompt chips, chat-bubble UI.
- Prompts are passed via a guest /tmp file instead of shell quoting, so long/Bengali/code prompts cannot break the command.
- API key is stored encrypted with an Android Keystore AES-GCM key (legacy plain-text keys are migrated and wiped); the key field is masked with a show/hide toggle.
- Removed WebView remote debugging from the OmniRoute dashboard.
- Version bumped to 5.1.0 / versionCode 6.

## Setup backup & restore (5.2.0)

- New "সেটআপ ব্যাকআপ ও রিস্টোর" section on the OmniRoute screen: export the whole OmniRoute setup (provider connections, combos, API keys, settings) to a single file the user picks via the system file picker, and restore it after a reinstall/rebuild instead of reconnecting every provider.
- Backup contents: the gateway data dir `~/.omniroute` (storage.sqlite + .env with STORAGE_ENCRYPTION_KEY; logs/call archives skipped), the synced OpenCode config, and app settings + API key in a manifest.
- Export stops OmniRoute first so SQLite flushes its WAL (a live copy could be corrupt), then restarts it. Restore validates the file, replaces the data dir while stopped, restores settings/API key, re-syncs the OpenCode config, and starts OmniRoute.
- Optional password: AES-GCM encryption (PBKDF2, 120k iterations) producing a `.omcbak` file; without a password it is a plain zip and the UI warns that it contains API keys and must be kept private.
- Version bumped to 5.2.0 / versionCode 7.

## Auto task routing (5.3.0)

- The user's four OmniRoute task combos (plan/code/fast/vision, Priority strategy) are now first-class in the app: they appear in the model picker and are registered in the generated OpenCode config.
- New "Auto Task Routing" model choice (default for fresh installs): Plan mode runs the `plan` combo, image/screenshot prompts run `vision`, short naming/summary/translate prompts run `fast`, and everything else runs `code`. The status line shows which combo was picked. Picking any other preset disables routing for that run.
- OpenCode's `small_model` (titles/summaries) is set to the `fast` combo.
- Version bumped to 5.3.0 / versionCode 8.
- Agent screen now shows an info card with the real workspace folder path and the active combo, stamps every message with its combo and time, and keeps the last 200 messages of history across restarts.

<!-- rebuild trigger: runs 11-12 failed in APK step after run 10 succeeded with same code -->

## Backup restore fix (5.3.1)

- Root cause of empty restore: stopping OmniRoute only killed the PRoot wrapper; the Node gateway could survive, keep the port, and overwrite the restored database. Backup/restore now waits until port 20128 is really closed (killing the gateway inside the guest if needed) and aborts instead of silently restoring into a live gateway.
- Backup and restore messages now report how many provider connections and combos are in the file; restoring an empty backup is refused with an explanation instead of wiping the current setup.

## Combo picker cleanup (5.3.2)

- Removed the built-in preset shortcuts (Best Coding, Best Free, direct model ids) from the combo picker: they were not the user's working combos and only caused confusion. The picker now shows Auto Task Routing plus the user's four task combos (plan/code/fast/vision). Any other combo name can be typed in the OmniRoute screen's Model ID field and is registered in the generated opencode.json, like the manual Termux setup.

## Simple OmniRoute API setup (5.3.3)

- The OmniRoute screen is now just: OmniRoute API key + combo name + Save, in Bengali. Saving generates opencode.json exactly like the manual Termux setup (provider omniroute, baseURL http://127.0.0.1:20128/v1, apiKey sk_omniroute when blank, model omniroute/<combo name>), with a preview of the generated config. Preset chips removed from this screen.

## In-app combo creation (5.3.4)

- New section on the OmniRoute screen: type a combo name and model IDs (one per line, e.g. gemini/gemini-3-flash-preview) and the app creates the combo directly through the local OmniRoute management API (POST /api/combos, Priority strategy, active), then makes it the current model and syncs opencode.json. A second button lists existing combos (GET /api/combos). No dashboard visit needed.

## Agent keeps working when leaving the screen (5.3.5)

- Agent run state (messages, tool lines, status, streaming text, timer, mode/model) moved into a session object outside the Agent screen. Leaving the Agent tab no longer cancels the running task or hides the previous chat; coming back rebinds to the same live state, and history remains persisted as before.

## Dashboard combos in the picker (5.3.6)

- The Agent combo picker now loads the user's real combos from OmniRoute (GET /api/combos) and lists them exactly as named in the dashboard, plus Auto Task Routing. Auto routing and defaults now use the dashboard's exact combo name "Code" (capital C) instead of "code".
- opencode.json now registers all of the user's known combos (learned from OmniRoute / created in the app) in OpenCode's model list, so any combo can be selected and called by name.

## Combo loading fixes (5.3.7)

- Combo fetch now tries the saved API key and then no-auth, refetches every time the picker is opened, and shows the actual load error in the picker instead of silently showing only Auto Task Routing.

## Self-check loop — the agent's eyes (5.5.0)

- New `runtime/SelfCheck.kt`: after a Build run that produces/changes an HTML file, the page is rendered in a hidden WebView (390x780) and screenshotted.
- The screenshot is sent to the user's own `vision` combo (resolved case-insensitively from their dashboard combos, never hardcoded) via OmniRoute `POST /v1/chat/completions` with an image_url data URI. The vision combo replies `VERDICT: OK` or `VERDICT: FIX` plus a concrete Bengali list of visible problems.
- On FIX, the problem list is fed back to the user's `code` combo to fix the same file, then re-screenshotted and re-checked — up to 3 rounds. Real errors (HTTP code, render failure, missing vision combo) are shown in chat instead of silently pretending it checked.
- Toggle in the Agent tab: "👁️ নিজে দেখে ঠিক করো (সেলফ-চেক)", on by default, persisted. Each round's screenshot and critique appear in the chat (image path persisted with the message), and Stop ends the loop.

## Claude Code engine (5.6.0)

- The agent engine is now Claude Code CLI instead of OpenCode (user decision:
  one agent only, bundled at build time like OpenCode was, no on-demand
  download, no engine choice). It runs through the local OmniRoute gateway
  (ANTHROPIC_BASE_URL=http://127.0.0.1:20128, saved OmniRoute key as
  ANTHROPIC_AUTH_TOKEN, routed combo as ANTHROPIC_MODEL) — no Claude API.
- Headless `claude -p --output-format stream-json --verbose`, prompt via
  stdin file, Plan mode = --permission-mode plan, Build =
  bypassPermissions with IS_SANDBOX=1 (guest runs as root),
  CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1, DISABLE_AUTOUPDATER=1.
  Session continuity via --resume (prefs key claude_session_id).
  stream-json assistant text/tool_use/tool_result/result events map to the
  same AgentEvent UI stream; checkpoint/changed-files/revert/auto routing
  and the 5.5.0 self-check loop are unchanged.
- Runtime readiness/bundle checks now look for
  usr/lib/node_modules/@anthropic-ai/claude-code/bin/claude.exe; the
  OpenCode server (:4096) and opencode.json sync are removed. Backup/restore
  of the OmniRoute setup is unchanged (old opencode.json in old backups is
  ignored harmlessly).
- Workflow bundle must install @anthropic-ai/claude-code@2.1.352 instead of
  opencode-ai (see ~/workspace/claude-code-workflow-change.txt); the arm64
  native binary arrives via @anthropic-ai/claude-code-linux-arm64 and is
  deduped like OpenCode was. APK grows (Claude binary ~330-420MB vs
  OpenCode ~268MB before compression).
