# Beacon protocol notes

Verified request/response shapes for every endpoint Beacon touches. Rule:
**never invent an endpoint or a field** — each row below must cite `file:line` in the
`open-webui` server source (the protocol ground truth). Update this file in the same
PR as the code change.

Verified against the `open-webui` server clone.

## Verification table (M0)

| Call | Request | Response (client-decoded shape) | Proof (open-webui clone) |
| --- | --- | --- | --- |
| `GET /api/version` | none | `{version, deployment_id}` | `backend/open_webui/main.py:2701-2706` |
| `GET /api/config` | optional `Authorization` (token or cookie accepted) | `{status, name, version, onboarding?, oauth{providers, auto_redirect}, features{…}, default_models, default_pinned_models, default_prompt_suggestions(+_i18n), user_count?, code{engine, interpreter_engine}, audio{realtime/tts/stt}, file{…}}` | `main.py:2289-2333` (auth/onboarding handling), `main.py:2495-2582` (v0.14.0 features block), `main.py:2584+` (default_*/code/audio/file keys) |
| `features.*` gates (v0.14.0 full set — Beacon decodes ALL, consumes as surfaces land) | — | Public: `slim`, `auth_sessions`, `tether`, `auth`, `auth_trusted_header`, `enable_signup_password_confirmation`, `enable_ldap`, `enable_signup`, `enable_login_form`, `enable_websocket`, `websocket_heartbeat_interval?`. Authenticated: `enable_api_keys`, `enable_password_change_form`, `enable_version_update_check`, `offline_mode`, `enable_pyodide_file_persistence`, `enable_public_active_users_count`, `enable_easter_eggs`, `enable_plugins`, `enable_tools`, `enable_functions`, `enable_tool_servers`, `enable_machines`, `enable_folders`, `folder_max_file_count?`, `enable_channels`, `enable_teams`, `enable_tasks`, `enable_encrypted_channels`, `enable_apps`, `enable_calendar(+_subscriptions/_publishing/_caldav)`, `enable_automations(+_webhooks)`, `enable_notes`, `enable_comments`, `enable_notifications`, `enable_context_compaction`, `enable_tool_permissions(+_auto)`, `enable_web_search(+_confirmation+content)`, `enable_code_execution`, `enable_code_interpreter`, `enable_image_generation`, `enable_video_generation`, `enable_autocomplete_generation`, `enable_title_generation`, `enable_follow_up_generation`, `enable_tags_generation`, `enable_community_sharing`, `enable_message_rating`, `enable_user_webhooks`, `enable_user_status`, `enable_admin_export`, `enable_admin_chat_access`, `enable_admin_analytics`, `enable_google_drive_integration`, `enable_onedrive_integration`, `enable_memories`, `enable_subagents`, `enable_skill_lazy_loading`, `enable_onedrive_personal?`, `enable_onedrive_business?` | `main.py:2495-2582`; `enable_machines`/`enable_tool_servers` both present, `enable_machines` stricter (`:2525-2527`); `enable_subagents` at `:2570` |
| `POST /api/v1/auths/signin` | `{email, password}` (`SigninForm`) | success: `{token, token_type, id, name, email, role, profile_image_url, expires_at?, permissions?}`; MFA: `{next_step: enroll\|verify\|recover, challenge_token, expires_in}`; pending: `{next_step: 'pending'}` | `backend/open_webui/routers/auths.py:663-668`; `backend/open_webui/models/auths.py:96-104` (Token/SigninResponse/SessionUserResponse), `:121-128` (MfaChallengeResponse/PendingUserResponse), `:173-175` (SigninForm) |
| API-key auth | `Authorization: Bearer sk-…` | keys are issued as `sk-{…}` and recognized by `get_current_user` | `backend/open_webui/utils/auth.py:374-376` (create_api_key), `:415-431` (sk- dispatch) |
| `GET /api/v1/models/list` | `query/view_option/tag/order_by/direction/page` | `{items: [{id, name, …}], total}` (`ModelAccessListResponse`; per-item `profile_image_url` in meta is excluded server-side) | `backend/open_webui/routers/models.py:227-239`; `backend/open_webui/models/models.py:237-240` |
| `GET /api/v1/models` (bare) | — | OpenAI-compat `{data: [...]}` — *compat surface only; Beacon uses `/list`* | `main.py:934-935` |

## Corrections log

- **The original blueprint claimed behavior flags come from `GET /api/v1/configs/`.** Wrong for the
  client: in current open-webui, `/api/v1/configs/` is the *admin* import/export surface
  (`routers/configs.py:100-134`); the surface the web UI (and Beacon) gates screens on is
  the public **`GET /api/config`** (`main.py:2289`). Corrected in the same commit as this note.

## Deviations / open questions

- DataStore uses a kotlinx-serialization `Serializer` instead of Proto — see `docs/decisions.md` ADR-0001.
- Cleartext http allowed app-wide in M0 (LAN self-host instances); per-server tightening at M4 — ADR-0002.
- Secret storage is a hand-rolled Keystore AES-GCM `SecureStore` (androidx.security-crypto is deprecated) — ADR-0003.
- `trustUserCa` requires process restart to apply in M0 (client is fixed at graph-build) — ADR-0004.

## Verification table (M1 — chat completions & streaming)

| Call / shape | Verified behavior | Proof (open-webui clone) |
| --- | --- | --- |
| `POST /api/chat/completions` | streaming completion; body dict (client controls shape; server pops `model_item`, `background_tasks`, `params`) | `main.py:1146-1153` |
| Client request body | `stream`, `model`, `messages`, `params{model_controls, stop}`, `files`, `filter_ids`, `tool_ids`, `skill_ids`, `terminal_id`, `tool_servers`, `features`, `variables`(+`chat_variables`), `model_item`, `session_id`, `chat_id`, `folder_id`, `id`, `message_ids`, `parent_id`, `user_message`, conditionals `regeneration_prompt`/`regeneration_message_id`/`assistant_message_id`, `background_tasks{title_generation, tags_generation, follow_up_generation}` | `src/lib/components/chat/Chat.svelte:4420-4495` |
| Wire frame format | `data: {json}\n\n` (blank-line separated); mid-stream errors as ``\n\ndata: {"error": {"message": …}}\n\n`` then `data: [DONE]` | `middleware.py:6444-6445`, `:6527-6528` |
| Streaming content-types | `text/event-stream` OR `application/x-ndjson` both carry the same `data:`-frame protocol | `middleware.py:6545-6549` |
| Server-side fold (client must mirror) | `choices[].delta`: `content`; reasoning via `reasoning_content` \| `reasoning` \| `thinking` (all three); `finish_reason`; `usage`+`timings` snapshot; `response.*` events folded via `handle_responses_streaming_event` into `output[]` items (`reasoning`/`message` typed, immutable-list semantics) | `middleware.py:3441-3524` (reasoning keys at `:3474`), `utils/response.py:405+` |
| Envelope event types (client switch) | `status`, `context_compaction`, `chat:active`, `response:completion`/`chat:completion`, `chat:tasks:cancel`, `chat:message:delta`/`message`, `chat:message`/`replace`, `chat:message:files`/`files`, `chat:message:tasks`, `chat:message:embeds`/`embeds`, `chat:message:error`, `chat:message:follow_ups`, `chat:outlet`, `chat:message:favorite`, `chat:title`, `chat:tags`, `source`/`citation` (+ `data.type == 'code_execution'` subcase), `confirmation`, `input`, `notification`, `typing`, `chat:reload`, `chat:list`, `chat:presence` | `src/lib/components/chat/Chat.svelte:1573-1710` |
| Envelope payload shapes | status`{data:{content?,done?}}`; source`{data:<source>}`; follow_ups`{data:{follow_ups:[…]}}`; title`{data:"<title>"}`; tags`{data:[…]}`; chat:completion`{data:{done?, output?}}` | `middleware.py:1241`, `:3289`, `:3630-3641`, `:3694-3715`, `:3740-3747`, `:3336` |
| Stop (user-level) | `POST /api/tasks/chat/{chat_id}/stop` — the *user-owned* cancellation; `/api/tasks/stop/{task_id}` is ADMIN-only + task-scoped | `src/lib/apis/index.ts:335-336`; `main.py:2180-2186` |
| `/api/chat/completed` | still called by the web client; server marks it deprecated (outlet filters now run inline during completion) — call it, honor inline behavior later via config | `src/lib/apis/index.ts:231`; `main.py:2142-2160` |
| Socket routing | `metadata.session_id` (socket.io id) rides into backend routing when the client is connected | `utils/chat.py:60,86,137,356` |

## Pending verification (needs a live dev instance)

- Exact 401 body shape for expired JWTs (refresh path at M4).
- `deployment_id` presence/absence variance (some proxies strip it).
- Whether `/api/v1/models/list` honors `view_option` values Beacon may want (M1).
## M4-d3 socket findings (2026-11-03, ai.anthonymiles.xyz v0.12.5)

| Topic | Finding | Evidence |
| --- | --- | --- |
| Transport gate | `ENABLE_WEBSOCKET_SUPPORT` defaults True → server runs WEBSOCKET-ONLY: `transports=['websocket']`, `allow_upgrades=upgrades=false`; polling handshake answers 400 "Invalid transport" | env.py:473, socket/main.py:124-125 + live curl |
| Handshake auth | `auth:{token}` rides the socket.io CONNECT packet; on acceptance the session enters room `user:{id}` | socket/main.py:611-641; live user-join ack returned the user |
| Client wiring | socket.io-client-java 2.1.2 encodes nested kotlin/java maps via toString() — payloads must be org.json objects (the user-join was delivered as the STRING "{auth=…}" and silently dropped) | in-app j.u.l frame trace `20["user-join","{auth={…}"]` |
| Event envelope | all middleware events ride socket event `events` as `{chat_id, message_id, data:{type,…}}` to room `user:{id}`; the HTTP SSE is the RAW upstream passthrough (OpenAI frames, no envelopes) | socket/main.py:1626-1673 + captured frames |
| chat:list | emitted at chat creation/finish via the emitter (SOCKET-ONLY); M1-era "chat:list in SSE" does not hold for 0.12.5 | main.py:296-307, middleware.py:243-246 |
| New chat flow | the CLIENT creates the chat first: POST /api/v1/chats/new (title inside `chat` dict — models/chats.py:673-675); a chat-less send = a TEMP chat server-side, nothing saved | Chat.svelte:4817-4847 + Beacon 2026-11-03 trace |
| task_ids response | with session_id+chat_id: `POST /api/chat/completions` → `{status: true, task_ids: [...], chat_id}` and the stream rides socket events (chat:completion deltas) | main.py:1813-1930 |
| Terminal event | `chat:completion {done:true, output, title, usage}` (middleware.py:6341-6379) | clone + fixtures |
| ask_user | builtin tool (builtin.py:634-740) emits `request:user_input` via event_call with `{questions,allow_other,timeout_ms}` nested under `data`; Beacon answers the original socket ack with `{answers:{id:label}}` or `{status:'cancelled',answers:{}}`. The older probe could not deliver the call, so the saved-chat HTTP resolve path remains as fallback | `backend/open_webui/tools/builtin.py:634-740`; `backend/open_webui/socket/main.py:1814-1862` |
| /api/chat/completed | reads `data['session_id']` unconditionally (utils/chat.py:353) and the outlet filters run INLINE on 0.12 (middleware.py:6377); Beacon sends session_id + skips the completed call for servers ≥0.10 | trace 400 "'session_id'" |

## Tool approval (2026-11-03, tool_approval.py)

| Topic | Finding | Proof |
| --- | --- | --- |
| Resolve form | `{call_id, action: 'approve'\|'reject'\|'answer', answers?, timed_out?}`; **approve is for NON-ask_user only** (ask_user → 400), reject sets status `rejected` + appends output "Error: tool call rejected by user.", answer is ask_user-only | utils/tool_approval.py:16-20, :119-160 |
| Resume | approve → resume `'tools'` (tools run next); reject (nothing pending) → tool_continuation + resume `'model'`; the resolve POST returns the RE-RUN completion response (SSE or `{task_ids}`) and a `chat:completion{output}` event rides sockets | tool_approval.py:162-185; main.py:1947-1952 |
| Pending shape | pending = function_call items with no function_call_output, not `approved:true`, status in `{pending,queued,requires_approval}` (in_progress = running) | tool_approval.py:23-31, :105-117 |
| Approval gate | the server asks for approval only when chat params `tool_approval_mode == 'ask'` (default `full` = run everything) | middleware.py:3136, :3341-3344, :5737-5744 |

## Memories surface (2026-11-03, memories.py)

| Call | Behavior | Proof |
| --- | --- | --- |
| `GET /api/v1/memories/` | `list[MemoryModel{id, user_id, type, path, content, meta, updated_at, created_at}]`; 404 when `memories.enable` off | routers/memories.py:31-42, :33-39, :55-63 |
| `POST /add` | `{content, type:'user'\|'context'=context, path?}` → MemoryModel; embedded 1-5s (managed sessions) | memories.py:71-74, :177-199 |
| `POST /{id}/update` | `{content?, type?, path?}`; none set → 400 | memories.py:546-571 |
| `DELETE /{id}` → bool | single-memory delete; the VECTOR row also goes | memories.py:610-631 |
| `DELETE /delete/user` → bool | wipes ALL the user's memories + the collection | memories.py:514-538 |
| timestamps | epoch SECONDS (`int(time.time())` — unlike the notes' nanoseconds; `epochToMillis` handles both by magnitude) | models/memories.py:61 |
| gate | `enable_memories` rides `/api/config` features = `memories.enable` | main.py:2486 |

The M4 "memories" item lands gated by `enable_memories`
(`MainActivity.kt` SurfaceRoute "memories"; drawer GatedRow).

## MFA sign-in (2026-11-03, mfa.py @ /api/v1/auths/mfa — main.py:890)

| Step | Behavior | Proof |
| --- | --- | --- |
| Sign-in challenge | `SigninResult` = SessionUserResponse \| `{next_step: enroll\|verify\|recover, challenge_token, expires_in}` \| `{next_step: 'pending'}` when MFA enabled; the challenge_token rides the FORM for API clients — the `mfa_challenge` cookie is the web-only leg | models/auths.py:121-128, :137-148, :150-171; utils/auth.py:665-691 |
| Verify | `POST /verify {challenge_token, code, recovery}` → SessionUserResponse (a later unverified call would 401 "Authenticator verification is required"); `recovery:true` consumes a one-time code | mfa.py:147-148; utils/auth.py:717-718; consume_factor mfa.py:283-285 |
| Enroll | `/enroll/start {challenge_token}` → `{manual_key, qr_code}` where qr_code = `data:image/svg+xml;base64,` (SvgPathImage); `/enroll/confirm {challenge_token, code, recovery}` → SessionUserResponse + `recovery_codes` | mfa.py:129-148; utils/mfa.py:259-281; auths.py:146-148 |
| Recover | `/recover {challenge_token, reset_token}` needs the ADMIN-issued reset token — Beacon keeps a typed message directing to the web UI | mfa.py:186-190; MfaRecoveryForm auths.py:166-168 |
| Rate limit | POST endpoints have an IP limiter (100/900s) — retries are user-visible, not silent | mfa.py:31, :41-48 |

## Channels live events (2026-11-03, channels.py + socket/main.py)

| Topic | Finding | Proof |
| --- | --- | --- |
| Post event | every message POST (and replies) re-emit `events:channel` to room `channel:{channel.id}`: `{channel_id, message_id, data: {type: 'message', data: {temp_id, ...message}}, user, channel}`; replies carry `message:reply` with the PARENT payload to the same room | channels.py:1440-1474 |
| Room membership | the user's session joins its channels' rooms during user-join — nothing extra for an API client | socket/main.py:670-675, :735-754 |
| Mute/active | `channel:mute` + member-active events ride the same event name to the acting user / room | channels.py:637-641 |
| Beacon fold | `SocketEnvelope` now carries `channel_id`; the channel screen quietly refetches (debounced 300ms) on `message`/`message:reply` | feature/surfaces |

## Terminal proxy correction (2026-11-03 device log + web client)

- The backend router is ONLY a list + catch-all proxy (terminals.py:4-5,
  :87-106, :112+). Every `files/*` verb lives on the UPSTREAM terminal server;
  shapes verified against the web client `src/lib/apis/terminal/index.ts`:
  `FileEntry {name, type:'file'|'directory', size?, modified?, writable?}`
  (:34-40 — **no path field**; clients compose cwd+name), list =
  `GET files/list?directory=` → `{entries, writable}` (:248-260), cwd GET
  (:227) / POST {path} (:619-639), read (:380 → `{content}`), view raw
  (:365/:432; preview=true only for pdf :452), upload = `POST
  files/upload?directory=` + multipart field `file` (:504-506 — the query, NOT
  a header; Beacon's X-Directory was wrong), mkdir POST {path} (:567-587),
  delete DELETE `?path=` (:595-611), move POST `{source, destination}`
  (:648-668), archive POST `{paths}` (:475-489). search/glob are extra
  features Beacon skips for now.
- Device evidence: `GET /api/v1/terminals// ← 200` with NO further calls = the
  connections list came back EMPTY for that account (ENABLE_TOOL_SERVERS off /
  no `terminal_server.connections` / group access not granted —
  terminals.py:90-106). The empty-state now names the admin lever.

## Machines migration — v0.14.0 terminals → machines (2026-12-16, gap-analysis Phase 1)

| Topic | Finding | Proof |
| --- | --- | --- |
| Router move | `machines.router` mounts at `/api/v1/machines`; the OLD `/api/v1/terminals/` prefix is NOT mounted — it falls into the SPA history fallback and answers **200 HTML** (never probe by status alone; probe by Content-Type) | main.py:835 |
| Capability gate | v0.14.0 sends BOTH `enable_tool_servers` AND `enable_machines` in `/api/config`; `enable_machines` is STRICTER (also requires ≥1 enabled `machines.connections` row). Pre-0.14 servers send only the former. Beacon resolves `enable_machines ?: enable_tool_servers` | main.py:2525-2527 |
| Machine list rows | `GET /api/v1/machines/` → `[{id, url, name, template_id?, scope?, config:{chat_uploads}}]`; `url` is `""` for OWNED (managed/local) machines — never assume a direct URL. Enabled-only rows, access-filtered | machines.py:536-557 |
| Files verbs | Every `files/*` verb rides the catch-all proxy `/{server_id}/{path:path}` — shapes UNCHANGED from the old terminals router (the table above still holds; `modified`/`created` remain fractional epoch-seconds) | machines.py:589; web src/lib/apis/machines/index.ts |
| Completion attach | The body normalizes `terminal_id` → `machine_id`; a PRESENT current key wins even when empty, so Beacon sends BOTH keys while attached (0.13 reads the legacy one, 0.14+ the current one). Web sends `machine_id` | utils/machines/__init__.py:34-52 (`machine_id_of`); main.py:1088 (`normalize_machine_id`); Chat.svelte:5640 |
| features.open_terminal | No longer consumed by the v0.14.0 middleware feature gate — Beacon keeps sending it for pre-0.14 parity; visibility is gated by the resolved machines flag instead | main.py:2495-2569 |
| Client probe | `MachinesApi` probes `/api/v1/machines/` then `/api/v1/terminals/` ONCE by Content-Type (JSON wins; 200 HTML = SPA fallback = not mounted), caches the winner for the process lifetime. Single-slash list route; per-server URLs trimEnd the prefix (the `machines//id` double slash re-triggers the SPA trap) | MachinesApi.kt; MachinesApiPrefixTest |

## Feature defaults (2026-11-03, models-defaults chain)

| Topic | Finding | Proof |
| --- | --- | --- |
| Admin panel save | Admin → Settings → Models saves `{DEFAULT_MODELS, DEFAULT_PINNED_MODELS, MODEL_ORDER_LIST, DEFAULT_MODEL_METADATA{capabilities, defaultFeatureIds?, builtinTools?}, DEFAULT_MODEL_PARAMS}` — ADMIN-only route | routers/configs.py:772-794 (set), src/lib ModelDefaultsPanel.svelte:102-122 |
| USER read route | `GET /api/v1/configs/models/defaults` → `{DEFAULT_MODEL_METADATA}` — `get_verified_user`, NOT admin-gated | routers/configs.py:780-784 |
| Server-side merge | the global defaults merge into EVERY listed model's `info.meta` where the key is absent (per-model wins); capabilities merge is dict-union with per-model precedence | utils/models.py:369-388 |
| Chip semantics (web) | the composer chips start ON when the selected models' merged meta lists the feature id | Chat.svelte:1118 |
| Feature defaults (2026-11-03, models-defaults chain) | per the composer's truth chain — the caller's `ui.webSearch`/`ui.imageGeneration` tool-modes (`GET /api/v1/users/user/settings`, users.py:466-483; values that read as always-on: `always/enabled/on/true/1`/true/1 — same semantics, original code), the model's merged `defaultFeatureIds` (own meta → the USER-readable global `GET /api/v1/configs/models/defaults` when absent, configs.py:780-784), and the model's capabilities (top-level `meta` on /list items — ModelModel.meta, models/models.py:199-217); all gated by `/api/config` same-flags | users.py:466-483; configs.py:780-784; models.py:199-217,224-229; Chat.svelte:1118 |

## Streaming fold semantics (2026-11-03, device logs)

| Topic | Finding | Evidence |
| --- | --- | --- |
| Delta events | task/socket completions deliver `response.output_text.delta` / `response.reasoning_text.delta` / `response.function_call_arguments.delta` under `chat:completion` batches or direct envelopes; payload = `{type, item_id, output_index, content_index, delta}` — item_id/index NOT always present (id-less deltas continue the last matching-family item) | middleware.py:5467-5498; middleware.py:4716-4758 |
| Fold model | accumulate ONE `output` item list: deltas APPEND into the item's content parts; every mutation = a fresh snapshot (the web's `applyResponseStreamEvent`) | src/lib |
| Snapshot merge | snapshots (terminal `chat:completion` output, `response.completed`, `output_item.added/done`) MERGE by id, or call_id+same-type; unmatched previous items SURVIVE — earlier tool rounds and reasoning must not vanish; a function_call_output shares its call's call_id and must never replace the call | merge-by-id semantics |
| Reasoning timing | the server stamps started_at/ended_at only at structural transitions; the client stamps locally so "Thought for N s" reads live | client-stamped |
| Live delivery | the shared throttled `chat:completion {output}` (0.15s cadence) lands in room `chat:{id}` — clients must JOIN via socket `events:chat {chat_id, data:{type:'join'}}`; the user room carries mostly chat:list/chat:active only | socket/main.py:866-925, :1628-1675 |

## Chat share/export (2026-11-03, chats.py)

| Call | Behavior | Proof |
| --- | --- | --- |
| `POST /api/v1/chats/{id}/share` `{share_mode?: 'continue'\|null}` | → ChatResponse carrying `share_id`; requires the `chat.share` permission (401 otherwise); re-sharing RE-SNAPSHOTS the existing share; `DELETE /{id}/share` → bool (unshare + grants cleared) | chats.py:2082-2155; ShareChatForm/shared_chats.py |
| Public link | `${origin}/s/${share_id}` (a web route; the client shows/sends the URL) | src/lib ShareChatModal.svelte:35 |
| Export md/json | CLIENT-built from the chat tree — no server export endpoint (the stats/export routes are admin analytics only) | web ExportMenu; chats.py:622-720 |

## Model picker source (2026-11-11, main.py + utils/models.py)

| Topic | Finding | Proof |
| --- | --- | --- |
| `GET /api/models` | the CHAT model list the web selector uses: base provider models ∪ ACTIVE workspace models ∪ arena; filter pipelines dropped; duplicate ids collapsed; access-filtered (`get_filtered_models`); response `{"data": [...]}` | main.py:933-977 (alias decorator at :934 for `/api/v1/models`); utils/models.py:93-199 |
| Disabled models | `is_active == false` workspace models NEVER reach /api/models (skipped at merge: models with no base override are omitted, base overrides are REMOVED) | utils/models.py:239 (`else: models = [m for m in models if m is not model]`) |
| `/api/v1/models/list` | workspace RECORDS ({items,total}, ModelAccessResponse) — NOT the chat list; lists inactive models too; paging/view_option live here | routers/models.py:232-300; models/models.py:508-511 |
| `loaded` | ollama base models carry `loaded: bool` = resident in memory (`expires_at` in the raw model); presets inherit it | utils/models.py:69, :271 |
| Beacon uses | the picker fetches `/api/models` (fallback `/api/v1/models/list` for very old servers); shows a dot for `loaded == true` | app/src/main/kotlin/dev/beacon/core/api/OwuiApi.kt `models()` |

## Chat search (2026-11-10, chats.py)

| Call | Behavior | Proof |
| --- | --- | --- |
| `GET /api/v1/chats/search?q=…` | → JSON array of `ChatTitleIdResponse` rows — the SAME shape as `GET /api/v1/chats/` list rows (id/title/updated_at/created_at/snippet/active/archived/last_read_at; no `pinned`), so the client reuses `ChatsListRow` | chats.py:900 (verified per docs/interface-mapping.md); row shape chats.py:351-359 |

Note: the share endpoint carries NO `allow_replies` field on this server version — the feature-map "allow replies M5" gap stays open until a server version exposes it (rule: never invent a field).

## Version-tree forks (2026-11-03, device DB proof)

| Topic | Finding | Evidence |
| --- | --- | --- |
| The fork save | a regenerated turn = POST /{id} with the FULL chat dict (`{chat:{models, history{messages,currentId}, messages}}`) — the web's saveChatHandler does this per send; the server's streaming upsert merges into the EXISTING node (never re-parents) | chats.py:1415-1466; Chat.svelte:4877-4890; models/chats.py:1134-1159 |
| The null-parent hazard | the streamed turn arrives via `upsert_message_to_chat_by_id_and_message_id`; the `{**existing, **incoming}` spread lets an incoming explicit parentId=null ERASE a locally-correct parent (device DB: the regen's node orphaned itself; the user turn fell off the active path). Clients must save the tree per turn and/or prefer a local parent over a server null. | models/chats.py:1158-1161 + the pulled rows |
| Branch navigation | the version pager per turn: holder = the node's parent childrenIds; the on-path index = the position of the current-path child among them; switching = set the branch's leaf + the tree save | same sources |

Beacon protocol deltas (2026-11-03 device-verified round-trips): note read/write via
`data.pages[].content.{json,html,md}` (models/notes.py:156-220, :748-772, :357-367,
NoteForm rejects pages at :474); files list carries meta.content_type (files.py:54).

## Notes mutations (2026-11-03, notes.py)

| Call | Behavior | Proof |
| --- | --- | --- |
| `DELETE /api/v1/notes/{id}/delete` | → bool; requires write access (owner/admin/grant), 404 if unknown | routers/notes.py:718-741 |
| `POST /api/v1/notes/{id}/pin` | a **toggle** (`toggle_note_pinned_by_id`, models:700); needs only READ access (:688); response recomputes `is_pinned` for this user (:701-702) | routers/notes.py:675-710 |
| `GET /api/v1/notes/pinned` | list pinned rows (unused for now; list already carries `is_pinned` per user via pinned ids :135-141) | routers/notes.py:156-182 |
| timestamps in list/get/update | `created_at`/`updated_at` are epoch **nanoseconds** — `int(time.time_ns())` on insert (models/notes.py:553-554); stale "timestamp in epoch" comment at :445-446. Beacon normalizes ns→ms by magnitude (feature/surfaces `noteUpdatedAtMs`). | models/notes.py:553-554 |
| `GET /api/v1/notes/{id}` | also returns `is_pinned` + `write_access` (admin/owner/grant, :309-320) | routers/notes.py:278-326 |

## Inline HTML cards (2026-11-04, M2-2 â€” Artifacts/FullHeightIframe port)

Web ground truth for the `frontier-UI` inline rendering (model HTML apps inside chat):

| Web surface | Behavior | Proof |
| --- | --- | --- |
| Artifacts panel iframe | `srcdoc` = the artifact's own document + `injectCsp(content, config.ui.iframe_csp)`; sandbox built from user settings — defaults: `allow-scripts allow-downloads allow-forms`, **allow-same-origin FALSE** (opt-in `iframeSandboxAllowSameOrigin`) | Artifacts.svelte:252-270; stores/index.ts:437-446 |
| FullHeightIframe (inline embeds) | URL-vs-raw-HTML auto-detect (`^(https?:)?//`); sandbox flags from the same settings (scripts on, forms/popup defaults off); height = the card's `postMessage {type:'iframe:height', height}` OR a same-origin contentDocument measure (cross-origin docs are NOT measurable) | FullHeightIframe.svelte:41-53, 143-180 |
| CSP injection | `<meta http-equiv="Content-Security-Policy">` inserted right after `<head>` — comment: "First CSP meta tag wins per spec, so any existing CSP in the HTML is effectively overridden" | csp.ts:6-12 |
| Dependency injection | Chart.js/Alpine are injected into the srcdoc ONLY when `allowSameOrigin` is on (Chart via a `parent.Chart` hand-off); no vendor injection otherwise | FullHeightIframe.svelte:91-141 |
| Chat-inline HTML tokens | DOMPurify-sanitized tokens render same-document (document mode); special-cased `<video>`/`<audio>`/YouTube-embed/plain-`<iframe src>` (native iframe, `sandbox` attr, height via a same-origin measure + 20px) | HTMLToken.svelte:17-135 |
| ui.iframe_csp | optional admin string on `GET /api/config` inside the `ui` object (absent by default → no CSP injected) | stores/index.ts:437-446 |

Beacon deltas (all client-side decisions, ADR-0013):

- **WebView-per-card instead of iframe-srcdoc** (Compose WebView ≈ the sandboxed
  frame): opaque navigation scope, `settings` = the sandbox gates — UI level: JS
  on, DOM storage OFF; MEDIA/TRUSTED (server-provenanced embeds): DOM storage on.
- **Height without iframes**: the shim (Beacon bootstrap) reports
  `Beacon.height(scrollHeight)` via the same-document bridge + MutationObserver —
  the web's `iframe:height` postMessage protocol maps onto it; cross-origin
  measuring is impossible either way, EXPAND (fullscreen sheet) is the fallback
  at the height cap.
- **Bridge by document class**: Artifact/Embed docs get the height-ONLY bridge
  (no clipboard/link API for arbitrary HTML); Beacon-built Mermaid/Chart docs get
  the full bridge (their content is ours).
- **Vendors by reference, not by default**: foreign docs get a vendor script tag
  only when the HTML references mermaid/Chart/beacon-katex (mermaid 12.1.0,
  chart.js 4.6.1, KaTeX 0.19.1 from assets — never CDN); chart configs ride an
  `application/json` script tag (`</`-escaped) parsed by the bootstrap.
- The superseded `assets/vendor/shell.html` (CSP-blocked its own inline
  bootstrap — never device-verified) is deleted; `CardDocument` builds the
  documents in Kotlin now (JVM-tested).
- Math in BUBBLES stays raw text: the old `beacon-katex` span wrapping leaked
  literal HTML into MiniMarkdown bubbles; a compose-side math renderer is a
  separate follow-up (M5).

## Device pass (2026-11-04, Pixel 10 Pro Fold, server v0.13.0)

| What | Result |
| --- | --- |
| render_frontier_ui embeds (chat 6fc19ae0) | the card renders INLINE between tool chips (its own dark theme baked server-side); 460dp cap + the Expand sheet (640dp, scrollable, pricing table intact) — the `embeds` sibling key on function_call_output is the channel this tool uses |
| Nonce-CSP cards | the card own `script-src 'nonce-'` CSP blocks the injected shim; the host-side evaluateJavascript measures carry height instead |
| Card subresources | maplibre-gl CDN css + storefront favicons 200 through the one OkHttp client (no credentials left the instance origin); a 404 favicon degrades to the empty response |
| Code-interpreter request | the server routed `execute_code` TO the client (the Code chip!); Beacon answered not-supported; the model fell back to inline fences — the client-execution leg stays post-M5 |

## Tool-call display/hide rules (2026-11-04, the "what renders vs hides" answer)

The web decides at DISPLAY time (ContentRenderer.svelte + messages/structuredOutput.ts):

| Rule | Behavior | Proof |
| --- | --- | --- |
| output[?].type = function_call | renders as a grouped collapsible tool chip (summary/args/result text inside the chip; consecutive same-kind tokens group) | structuredOutput.ts:97-104, 207-250, 358-387 (GROUPABLE_OUTPUT_TYPES + flushDetails) |
| function_call_output | NEVER its own display — folded into the paired function_call chip by call_id; only display_file results inline as a file part | structuredOutput.ts:365-404 (getInlineFileFromToolOutput) |
| ask_user pending/in_progress | HIDDEN as chip — the interactive dialog IS its display; ANSWERED ask_user keeps the chip | structuredOutput.ts:407-413 |
| text-mode <details> blocks | ALL details lift out of plain content (depth-tracked extractor); type="tool_calls" = chips; type="reasoning" = collapsible thinking; type="code_interpreter" = its own card; the rest stripped in analysis paths | ContentRenderer.svelte:24-68, utils/index.ts:1074-1101, removeAllDetails |
| message.embeds | FullHeightIframe per embed, allowScripts true / allowPopups TRUE / allowForms default-true / allowSameOrigin default-FALSE; HIDDEN in readOnly (shared/export rendering) | ResponseMessage.svelte:755-772 |
| open_webui:context_compaction | its own summary label in the flow | structuredOutput.ts:423-431 |
| reasoning_details output key | server-stripped before replay to the LLM (metadata-bound), never client-displayed from this key | middleware.py:1938-1940, 2210-2213 |

Beacon alignment status (this session): pairing + grouping = ToolCall chip w/ result
attach; pending ask_user hidden (parity); text-mode reasoning/code_interpreter
details lifted/stripped in the Segmenter; embeds = CardKind.Embed cards
(readOnly contexts do not exist client-side yet; the M4-landed share/export is
client-built markdown/json).

## display_file auto-open event (2026-11-06, chat f18050dd device DB + clone)

| Topic | Finding | Proof |
| --- | --- | --- |
| terminal:display_file | the Open Terminal `display_file` builtin emits `{type:'terminal:display_file', data:{path, page?}}` (path resolved against the session cwd) — the web OPENS the file viewer on it (Chat.svelte `terminalEventHandler` → `displayFileHandler`); skipped server-side when `inline:true`, `displayed:true`, or `exists:false` | middleware.py:968-991 (terminal_event_handler), Chat.svelte:1282-1290 |
| not unordered | tool result JSON also rides the normal function_call_output fold — `{type:'file', source:'open_terminal', terminal_selector, terminal_id, path, name, mime_type, displayed:false}` — the client pairs the event's `path` with the folded File part to resolve the terminal server | device DB chat f18050dd (display_file → /home/user/beacon-ui-design.md); builtin.py:3123+ |

Beacon deltas: `terminal:display_file` → `StreamEvent.TerminalFileDisplay` →
the engine matches the pending path against the folded `ChatPart.File`
(`terminalPath`) → `fileDisplays` SharedFlow → the UI auto-navigates to the
native file viewer. The instance-file branch (`source:'open_webui'`) never
emits the event (`displayed:true` — it renders inline as a File part chip;
web parity getInlineFileFromToolOutput).

## Title generation on app-created chats (2026-11-06)

| Topic | Finding | Proof |
| --- | --- | --- |
| The gate | `is_new_chat = 'parent_id' in form_data and form_data['parent_id'] is None and not form_data.get('chat_id')` — the server pops `title_generation` ONLY for id-less sends; the per-completion `background_tasks_handler` (middleware.py:3620+ `TASKS.TITLE_GENERATION in tasks`, saved chats only) is what actually generates + emits `chat:title` | main.py:1259, :1367-1370, :1538-1559; middleware.py:3653-3660 |
| Web rule | the client creates the chat first (initChatHandler → POST /chats/new) AND still sends `title_generation` on the first turn: `!_chatId \|\| (userMessage.parentId === null && createMessagesList(...).length === 2)` | Chat.svelte:4489-4500 |

Beacon delta: gate on FIRST TURN, not on chat-id-absent — Beacon's create-first
flow always has the id by send time, so the old `isNewChat` gate never fired
and app-started chats got no LLM title. `firstTurn = !regenerate && !continue &&
(isNewChat || createdThisSend)`.

## 0.3 fixes & additions (2026-11-11)

| Topic | Finding | Proof |
| --- | --- | --- |
| Hidden models | `meta.hidden` is a per-model flag the SERVER persists but does not filter out of `/api/models` (`is_active=false` is dropped server-side; `hidden` is not) — the WEB filters client-side. Beacon decodes `info.meta.hidden` (and the flat `meta.hidden` variant) and must skip those rows in the picker + resolution fallback | models_db.py:327-329 (persistence); Selector.svelte:308, 757 (web filter `!(item.model?.info?.meta?.hidden ?? false)`) |
| Folder chats paging | The LIGHT route is `GET /api/v1/chats/folder/{id}/list?page=N` → Lite ChatTitleIdResponse rows, server-side page limits 60 (0.6.x) / 10 (newer). The sibling `GET /api/v1/chats/folder/{id}` returns FULL ChatResponse trees (every chat's whole history JSON) — decoding a large folder OOM'd the app (0.3 report) | chats_0636.py:225-243 (limit 60); chats.py:1025-1051 (limit 10, main) |
| Archived chats | `GET /api/v1/chats/archived?page=N` → ChatTitleIdResponse lite rows; unarchive is the same `POST /api/v1/chats/{id}/archive` toggle used to archive. Until 0.3 the app toggled archive with NO reachable list — archived chats were trapped | chats.py:324-358 |
| Banners | `GET /api/v1/configs/banners` → `[{id, type, title?, content, dismissible, timestamp}]`; type ∈ info·success·warning·error. No per-user "dismissed" store on the wire — dismissal is DEVICE-side (Beacon: ServerSettings.dismissedBannerIds) | routers/configs.py:505-510; config.py BannerModel:1544-1551 |
| Visualizations tool | NEW built-in tool `render_visualization(title, html, libraries=["chartjs"]?)`: models emit interactive charts/diagrams/calculators into the chat. Validates title 1-160 chars, html ≤256 KiB, returns `{'status':'accepted'}` on the SAME turn (the card's HTML travels in the call arguments, never as output). OFF by default — enabled per model under Builtin Tools; admins rewrite its instructions via Admin Settings › Interface › Visualization Prompt or `VISUALIZATION_PROMPT_TEMPLATE` | tools/visualizations.py; docs (0.6.19 release notes) |
| Visualization dispatcher | The direct call (`render_visualization` args) AND a batched dispatcher form exist: a `builtin:call_tool` function_call whose arguments are `{"calls":[{tool_name, params}]}` — Beacon scans `calls[]` for name `render_visualization` and uses its `params` | viz_arguments.ts / dispatch.ts (fetched src/ capture) |
| Visualization render contract (web) | Web renders in a sandboxed iframe (`sandbox="allow-scripts"`, srcdoc from `visualizationDocument()`): own CSS reset + `--owui-background/-surface/-text/-muted/-border/-accent` custom properties; `window.openwebui.context` (theme/colors) IN; `window.openwebui.sendMessage(text)` asks the parent to submit a follow-up; chart.js loaded when `libraries` includes `chartjs` | VisualizationToolCall.svelte; viz_frame.ts; viz_runtime.ts (src/ capture, .tmp/owui/) |

## Default-model resolution (2026-11-11, the admin + user account default)

| Topic | Finding | Proof |
| --- | --- | --- |
| Resolution order (web) | per-chat selection → the account's saved preference list `$settings.models` (string[]) → `$config.default_models` (comma-split) → FIRST AVAILABLE model; every preference id is validated against AVAILABLE before it wins | src/lib/utils/index.ts `resolveDefaultModelIds` (utils CreateChatList); Chat.svelte `normalizeSelectedModels(models, modelIds, $settings?.models, $config?.default_models?.split(','))` |
| Available = non-hidden | `models.filter(m => !m.info?.meta?.hidden)` gates EVERY preference and the final fallback — hidden models can never win a default | utils/index.ts resolveDefaultModelIds; Selector.svelte:308 |
| Admin default | `/api/config` `default_models` = group-resolved defaults when the user's groups define one, else `ui.default_models` (admin's Default Models setting) | main.py:2565 (`','.join(group_defaults) if group_defaults else config.get('ui.default_models')`); main.py:2366 resolve_group_default_models |
| User default sync | the web POSTs its WHOLE settings object to `/api/v1/users/user/settings/update` (top-level spread) and GET /user/settings returns it whole — so the account's `models` preference list is a TOP-LEVEL key of the user-settings payload (backend stores it verbatim: UserSettings `ui: dict` with extra='allow') | src/lib/apis/users/index.ts `updateUserSettings` (body: JSON.stringify({...settings})); models/users.py UserSettings |

Beacon: `ChatViewModel.resolveModel` is now that exact chain (device pick →
user-settings `models` list → admin default → first non-hidden), each id
validated against the available (non-hidden) model list when one has loaded.

## Device-side persistence rules (app behavior, no wire change)

- `SessionStore.signOut` clears ONLY auth (SecureStore) + identity/version —
  remembered `serverUrl`, theme, reasoning effort, hidden nav rows, banner
  dismissals, and the model-name/chip caches survive sign-out and re-auth
  (user request 2026-11-11). A different-instance sign-in overwrites the URL.
- The onboarding URL field prefills from the remembered `serverUrl`.

## Agent views & internal message rows (2026-12-17, gap-analysis Phase 3 B1)

Terminal agents (Codex app-server, Claude Code/Pi, ACP, Open Terminal) keep
each tool call's own event in `provider_data`/`native`; the web turns those
events into structured per-runner views (agentViews.ts) instead of generic
tool chips. Beacon ports the resolver verbatim — no new endpoints.

| Topic | Finding | Proof |
| --- | --- | --- |
| The resolver | `agentView(item, result)` reads `provider_data ?? native`; `ask_user` never gets a view; per-runner name match (Codex commandExecution/fileChange, ACP kind execute/read/search/fetch, Claude Bash/Edit/MultiEdit/Write, terminal names) | agentViews.ts:130-288 |
| Codex | `item/started`+`item/completed` → `output.tool(..., provider_data=item)`; commandExecution rows carry command/exitCode/aggregatedOutput; fileChange rows carry per-file diffs | codex.py:164-172 |
| Claude Code/Pi | tool_use → provider_data=block; the tool_result event REPLACES provider_data with the whole message — `tool_use_result.structuredPatch` carries the edit's hunks (only for a matching filePath) | claude_code.py:138-139, :143-153 |
| ACP | tool_call/tool_call_update → provider_data=tool.copy(); permission requests nest the call under `params.toolCall` | acp.py:136-147; agentViews.ts:169-172 |
| output.tool() fold | done=True appends `out_<call_id>` output and REMOVES the prior function_call_output for the same call_id | output.py:159-182 |
| Open Terminal | no provider_data → matched by tool name + result shape (run_command/read_file/grep_search/glob_search/list_files/write_file/run_program/replace_file_content) | agentViews.ts:290-433 |
| Diff engine | jsdiff v9 semantics: line-level Myers, context 3, maxEditLength 2000 bail-out → the edit shows without a preview | agentViews.ts:25 + diff@9.0.0 (package.json:113 pins ^9.0.0) |
| Internal rows | `isInternalMessage` = `meta.internal === true && type ∈ {subagent,timer,process,message}`; UserMessage dispatches TimerRow/ChatMessageRow/ProcessResultRow/SubagentResultRow | utils/index.ts:1496; UserMessage.svelte:379-386 |
| Report shapes | process: `[BACKGROUND PROCESS COMPLETE - id]` … Command/Status+Exit code (or `Status: unknown` when lost)/Log/`--- OUTPUT ---`; subagent: `[ASYNC SUBAGENT COMPLETE - id]` … Title/Original task/Context provided/Subagent chat/Status+Duration/`--- RESULT ---`; both via insert_internal_message with `meta={'internal': True, ...}` | subagents.py:610-628, :987-1023, :523-534 |
| Group summary | agent views count by KIND ("Ran 2 commands, Read 3 files"); other tools still count by name | ConsecutiveDetailsGroup.svelte:157-267 |
| Builtin labels | run_program → "Ran program" etc. when the model wrote none | builtinToolLabels.ts:7-30 |

Beacon deltas: `ChatPart.AgentCall(callId, name, view)` (sealed AgentView
hierarchy) replaces the generic ToolCall exactly when `agentOrTerminalView`
fires — same call_id pairing, same detailRuns grouping; `StoredMessage.meta`
+ `RenderMessage.internalType` drive the internal rows (InternalRows.kt,
DiffBlock.kt). No config gate: the parts exist only when the wire delivers
them (upstream gates agent SURFACES with `enable_subagents`, not chat rows).

## OAuth sign-in (2026-12-17, gap-analysis Phase 3 C)

| Topic | Finding | Proof |
| --- | --- | --- |
| Config block | `GET /api/config` `oauth` = `{providers: {key: displayNameString}, auto_redirect: bool|null}` — values are FLAT strings (`provider.get('name', name)`); EMPTY map when `oauth.enable` false; the web hides buttons AND auto-redirect on an empty map | main.py:2485-2492; auth/+page.svelte:235, :467 |
| Login route | `GET /oauth/{provider}/login` starts the provider flow; callback at `/oauth/{provider}/login/callback` (+ legacy path) | main.py:3069-3071, :3074-3092 |
| Callback redirect | ALWAYS 302s to `{redirect_base_url}/auth` where `redirect_base_url = webui.url or request.base_url`; carries exactly one signal: `?error=…` (URL-encoded), `?pending=1` (awaiting admin activation), `?mfa=1`, or nothing (plain token) | oauth.py:2360-2367, :2415-2417, :2419-2428 |
| Token cookie | `token` — httponly=FALSE, so a client can read it; the web reads document.cookie on /auth and adopts it | oauth.py:2430-2437; auth/+page.svelte:163-189 |
| MFA cookie | `mfa_challenge` — httponly, path-scoped `/api/v1/auths/mfa`; its VALUE is the challenge_token | oauth.py:2419-2427; mfa.py:32 |
| MFA bootstrap | `POST /api/v1/auths/mfa/challenge` reads the challenge from the Cookie header (no body) and names the step; origin guard demands `Origin` == configured webui.url origin (403 otherwise); response `{next_step: enroll|verify|recover, challenge_token, expires_in}` — the SAME token verify/enroll-confirm consume; enroll can REPLACE (mfa.py:184-185) | mfa.py:107-127 (origin :110-114), :183-188; models/auths.py:123-126 |
| Token identity | the OAuth session JWT is the same shape a password sign-in yields (`source='oauth'`) — same session store, same alias bucket | utils/auth.py:703-727 (create_signin_response) |
| Auto-redirect rule | the web auto-opens the single provider ONLY when `auto_redirect && providers.size==1 && features.auth != false && enable_login_form === false && !enable_ldap && !auth_trusted_header && !onboarding` | auth/+page.svelte:230-246 |

Beacon deltas: `OAuthConfig` decodes the config block tolerantly (object-shaped
provider names and blank names fall back to the key — schema velocity);
provider buttons + "or" divider render on the Auth step when the map is
non-empty (auth/+page.svelte:467-596 parity); `autoRedirectProvider` mirrors
the web's SSO-only rule exactly. The login sheet (OAuthProviderSheet) hosts
`{base}/oauth/{provider}/login` in a WebView on the DEFAULT global cookie
store, intercepts the callback by EXACT path `/auth` + instance-host match
(Keycloak-style `/…/auth` endpoints never match), reads `token`/`mfa_challenge`
via CookieManager (retrying the cookie-store race, then failing), and feeds
`OAuthResult` back: token → `adoptCredentials(AuthMethod.Password, token)`
(same Keystore alias as password sign-in); challenge → `mfaChallenge` bootstrap
→ the existing MfaVerify/MfaEnroll steps. KNOWN LIMITATION: when the instance's
`webui.url` is configured on a DIFFERENT host, the callback redirects there and
the host check does not match — sign-in completes in the sheet but Beacon does
not intercept; the user closes and signs in by password/API key.

## Tasks surface (2026-12-17, gap-analysis Phase 4 B3)

Wire proof verified against the open-webui clone (v0.14.0 line) at
/home/deck/open-webui; every Beacon delta below cites these lines.

| Item | Evidence | file:line |
| --- | --- | --- |
| Mount + gate | tasks router mounted at `/api/v1/tasks`; EVERY route behind `check_tasks_enabled` → 403 `FEATURE_DISABLED('Tasks')` unless `tasks.enable` | main.py:828; routers/tasks.py:42-46; config.py `ENABLE_TASKS` default False |
| Client flag | `features.enable_tasks` in `/api/config` | main.py:2532 |
| List | `GET /api/v1/tasks/?page=N` → `TaskListResponse {tasks, total, has_more}`; page ≥1, fixed `TASK_PAGE_SIZE=50` (no limit/skip params); default sort `updated_at` desc | routers/tasks.py:59-62, :187-235; models/tasks.py:53 |
| Query params | `folder_id`, `assigned_to_me`, `created_by_me`, `search`, `status[]`, `category[]` (+`none`), `priority[]`, `assignee_id[]`, `folder[]`, `tag[]`, `updated_at_gte` (epoch SECONDS) | routers/tasks.py:187-203 |
| Row shape | TaskModel: id, folder_id, number, user_id, title, description?, status, priority?, assignee_id?, due_date?, status_at, status_durations?, started/completed/canceled_at?, data?, meta?, created_at, updated_at — timestamps epoch SECONDS | models/tasks.py:151-176 |
| TaskResponse extras | folder{id,user_id,name,icon,statuses}, user{id,name}, assignee{id,name}, chat_count, write_access?, tags[{id,name,color}] — `folder.statuses` is the RAW folder meta list (may be empty) | routers/tasks.py:49-56; models/tags.py:210-217 |
| Status vocabulary | glyphs backlog/todo/in_progress/waiting/done/canceled; folder-defined statuses live in folder.meta; EMPTY meta → `DEFAULT_TASK_STATUSES` fallback (ids = glyph names) — clients must mirror the fallback | models/tasks.py:34-51 |
| Priorities | `urgent/high/medium/low`, most urgent first; none stores null | models/tasks.py:34 |
| Create | `POST /create` TaskForm{folder_id*, title*, description?, status?, priority?, assignee_id?, due_date?, tags?}; omitted status → server default | models/tasks.py:193-213; routers/tasks.py:288-289 |
| Update | `POST /id/{id}/update` (NOT PATCH) TaskUpdateForm all-optional; ONLY fields PRESENT in the body are considered (model_fields_set); unchanged values are no-ops; null CLEARS except title/status (400) | routers/tasks.py:395-408; models/tasks.py:228, :497 |
| Delete | `DELETE /id/{id}/delete` → bare `true` | routers/tasks.py:449-450 |
| Tags | `GET /id/{id}/tags`; `POST /id/{id}/tags` {name}; `DELETE /id/{id}/tags` WITH a JSON body {name}; PATCH adds {name,color} (color regex `^[a-z][a-z0-9-]*$`) | routers/tasks.py:346-347, :364-365, :377 |
| Assignees | `GET /assignees?folder_id=&query=` → BARE `[{id,name}]` | routers/tasks.py:236 |
| Tag catalog / count | `GET /tags?folder_id=` → bare `[{id,name,color,count}]`; `GET /count?folder_id=` → `{count}` (folder subtree) | routers/tasks.py:262, :276 |

Beacon deltas: `core/api/TasksApis.kt` (list/create/update/delete/tags/
assignees; update bodies carry ONLY the edited fields — never defaults, since
presence is the signal); `feature/surfaces/TasksScreen.kt` (own `TasksViewModel`;
paged list rides scroll-end against `has_more`; full-screen editor overlay —
material3 1.4.0 has no Dialog; the client mirrors the DEFAULT_TASK_STATUSES
fallback and labels statuses folder-name → glyph vocabulary → humanized id, so
custom workflows render without crashes). Sidebar/rail rows + the Settings
toggle are gated by `features.enable_tasks` (hidden when false); the route is
`surface/tasks` and refreshes on resume like the other drawer surfaces.

## Automations surface (2026-12-17, gap-analysis Phase 4 B4)

Wire proof verified against the open-webui clone (v0.14.0 line) at
/home/deck/open-webui; every Beacon delta below cites these lines.

| Item | Evidence | file:line |
| --- | --- | --- |
| Mount + gate | automations router mounted at `/api/v1/automations`; EVERY route behind `check_automations_permission` → 403 `UNAUTHORIZED` unless `automations.enable` (config default TRUE); non-admin users additionally need the `features.automations` permission (default False) | main.py:836; routers/automations.py:62-75; config.py:2165, :2015 |
| Client flags | `features.enable_automations` AND `features.enable_automation_webhooks` — SINGULAR "automation" (not "automations") | main.py:2539-2540; auth-only block main.py:2512-2514 |
| List | `GET /api/v1/automations/list?page=N` → a BARE `{items, total}` dict — NO `has_more`; page ≥1 with fixed `PAGE_ITEM_COUNT=30`; params query/status/folder_id/view; default sort created_at desc; unknown status filter silently unfiltered | routers/automations.py:54, :254-258, :312; models/automations.py:333-336 |
| TIMESTAMP TRAP | created_at/updated_at/last_run_at/next_run_at/expires_at are epoch NANOSECONDS (`int(time.time_ns())`) — NOT the chats/tasks SECONDS; the API layer keeps them raw and `epochToMillis` normalizes by magnitude | models/automations.py:246, :387, :440 |
| Row shape | AutomationModel: id, user_id, folder_id?, name, data, meta?, is_active, last_run_at?, next_run_at?, expires_at?, state?, created_at, updated_at + AutomationResponse extras last_run, next_runs, user, write_access, access_grants — the webhook token is NULLED for non-owners | models/automations.py:180-196, :220-226; routers/automations.py:306 |
| data JSON | triggers[] of {type:'schedule', rrule} or {type:'webhook', token?, allow_get?} — AT MOST ONE webhook trigger per automation (400 otherwise); action of {type:'prompt', prompt*, model_id*, machine?, target?} or {type:'code', code*, model_id*, machine?, target?} | models/automations.py:66-148; routers/automations.py:86-93 |
| Create | `POST /create` AutomationForm{name*, data*, folder_id?, meta?, is_active? (default TRUE), expires_at?}; the webhook token is SERVER-GENERATED — clients never send it | models/automations.py:211-217, :248; routers/automations.py:288-289 |
| Update | `POST /{id}/update` — FULL REPLACE, not a patch: name/folder_id/data/meta are assigned directly (an omitted meta is CLEARED); is_active applied iff not None AND the form default is True, so omitting it RE-ENABLES a paused automation — always send it explicitly; webhook tokens + target refs preserved server-side; a code change resets state | routers/automations.py:401; models/automations.py:356-389 |
| Toggle | `POST /{id}/toggle` — NO body param; flips is_active → AutomationResponse | routers/automations.py:471-492 |
| Run | `POST /{id}/run` — optional {variables}; fire-and-forget; last_run_at stamped before dispatch; returns AutomationResponse | routers/automations.py:498-536 |
| Runs | `GET /{id}/runs` → BARE list of run rows {id, automation_id, chat_id, status, error, output, created_at} | routers/automations.py:694 |
| Delete | `DELETE /{id}/delete` → the BARE boolean delete result with status 200 — a 200 body of `false` means nothing was removed; owner/admin only (403 otherwise) | routers/automations.py:627-648 |
| Webhook trigger | `GET\|POST /hooks/{id}/{token}` — the token in the URL IS the credential; 404 unknown, 405 method not allowed (GET when allow_get false), 409 expired, 429 rate-limited, 202 accepted | routers/automations.py:582-621 |
| Folder-scoped list | `GET /api/v1/folders/{id}/automations` → bare array with user_name/can_edit/can_manage | routers/folders.py:918-958 |

Beacon deltas: `core/api/AutomationsApis.kt` (list/create/update/toggle/run/
delete; the update body carries the COMPLETE form — untouched fields are echoed
because the route is a full replace; delete decodes the bare boolean instead of
trusting the 200 status); `feature/surfaces/AutomationsScreen.kt` (own
`AutomationsViewModel`; paged list derives hasMore from `page*30 < total` since
the wire has none; full-screen editor overlay — material3 1.4.0 has no Dialog;
the model picker rides `OwuiApi.models()` → `/api/v1/models/list`). Sidebar/rail
rows + the Settings toggle are gated by `features.enable_automations` (hidden
when false); the route is `surface/automations` and refreshes on resume like the
other drawer surfaces.

## Calendar surface (2026-12-17, gap-analysis Phase 4 B5)

Wire proof verified against the open-webui clone (v0.14.0 line) at
/home/deck/open-webui; every Beacon delta below cites these lines.

| Item | Evidence | file:line |
| --- | --- | --- |
| Mount + gate | calendars router mounted at `/api/v1/calendars`; EVERY route behind `check_calendar_permission` → 403 `UNAUTHORIZED` unless `calendar.enable` (config default TRUE); non-admin users additionally need the `features.calendar` permission (default True) | main.py:837; routers/calendar.py:63-75; config.py:2160, :2017 |
| Sub-feature gates | `calendar.subscriptions.enable` / `calendar.publishing.enable` / `calendar.caldav.enable` (all config default TRUE) gate subscribe/publish/CalDAV routes via `_check_calendar_feature`; the surface does not expose them yet | main.py:2417-2419; routers/calendar.py:131-139, :238, :299, :318, :766-800; config.py:2161-2163 |
| Client flags | `features.enable_calendar` + `enable_calendar_subscriptions` / `enable_calendar_publishing` / `enable_calendar_caldav` | main.py:2535-2538 |
| List | `GET /api/v1/calendars/` → a BARE `list[CalendarAccessResponse]` (CalendarModel + `user` owner + `write_access`); includes a VIRTUAL system row `{id: "__scheduled_tasks__", name: "Scheduled Tasks", is_system: true}` when automations exist — clients must tolerate `is_system` rows and never offer delete on them | routers/calendar.py:163-204, :60, :186-199; models/calendar.py:248-251 |
| TIMESTAMP TRAP | created_at/updated_at (calendars) and start_at/end_at/created_at/updated_at (events) are epoch NANOSECONDS (`int(time.time_ns())`) — same magnitude rule as automations; the API layer keeps them raw, `epochToMillis` normalizes | models/calendar.py:291, :508, :838 |
| Events (range) | `GET /events?start=&end=[&calendar_ids=a,b]` → a BARE list; start/end are ISO-8601 LOCAL datetime strings (e.g. `2026-04-01T00:00:00`, NOT epoch — 400 otherwise); the server expands stored RRULEs AND synthesizes virtual events from automation runs (id `run_{id}`, calendar_id `__scheduled_tasks__`, meta {automation_id, run_id, chat_id, status}) | routers/calendar.py:352-511, :370-377, :480-507 |
| Events (search) | `GET /events/search?query=&skip=&limit=` → the ONLY wrapped response `{items,total}` (CalendarEventListResponse, limit default 30) | routers/calendar.py:538-547; models/calendar.py:256-258 |
| Event row | CalendarEventUserResponse: id, calendar_id, user_id, title, description?, start_at, end_at?, all_day, rrule?, color?, location?, data?, meta?, is_cancelled, attendees[], created_at, updated_at + `user`; attendee row {id, event_id, user_id, status ∈ accepted/declined/tentative/pending} | models/calendar.py:124-158, :253-255 |
| Create | `POST /events/create` — CalendarEventForm{calendar_id*, title*, start_at*, description?, end_at?, all_day?, rrule?, color?, location?, data?, meta?, attendees?}; invalid rrule → 422 | models/calendar.py:209-221; routers/calendar.py:516-536 |
| Update | `POST /events/{id}/update` — FIELDS-SET: `exclude_unset` applies ONLY present fields; data/meta MERGE (not replace); attendees present → REPLACE the list — untouched keys must be ABSENT from the body | routers/calendar.py:562-597; models/calendar.py:805-871 |
| Delete | `DELETE /events/{id}/delete` → `{"status": true}` — decode the body, never trust the 200 alone | routers/calendar.py:599-623 |
| RSVP | `POST /events/{id}/rsvp` — RSVPForm{status: accepted/declined/tentative/pending} → `{"status": true, "rsvp": status}`; 404 when the caller is not an attendee | routers/calendar.py:625-649; models/calendar.py:240-241 |

Beacon deltas: `core/api/CalendarApis.kt` (calendars/events/search/
createEvent/updateEvent/deleteEvent/rsvp; events + search ride
URLEncoder-encoded query strings — the TasksApis pattern; delete decodes the
`{"status"}` boolean instead of trusting the 200 status);
`feature/surfaces/CalendarScreen.kt` (own `CalendarViewModel`; month cursor
`monthIndex = year*12 + (month-1)` → ISO local month range for the wire;
day-grouped agenda; full-screen event editor overlay — material3 1.4.0 has no
Dialog; the editor sends ONLY owned fields because the update is fields-set
with data/meta merge; RSVP controls appear only when the caller's attendee row
matches `sessionUser().id`; the virtual Scheduled Tasks row filters like any
other calendar). Sidebar/rail rows are gated by `features.enable_calendar`
(hidden when false); the route is `surface/calendar` and refreshes on resume
like the other drawer surfaces.

## Teams surface (2026-12-17, gap-analysis Phase 4 B6)

Wire proof verified against the open-webui clone (v0.14.0 line) at
/home/deck/open-webui; every Beacon delta below cites these lines.

| Item | Evidence | file:line |
| --- | --- | --- |
| Mount + gate | teams router mounted at `/api/v1/teams`; EVERY route behind `check_teams_enabled` → **404** (NOT 403) unless `teams.enable` (config default FALSE — unlike calendar/automations); non-admins additionally need the `features.teams` permission to CREATE (default False) → 401 UNAUTHORIZED | main.py:827; routers/teams.py:37-40, :91, :101; config.py:2150, :2003 |
| Client flag | `features.enable_teams` | main.py:2531 |
| List | `GET /api/v1/teams/?archived=` → a BARE `list[TeamResponse]`; TeamResponse = TeamModel + `member_count` + `role` where role is the CALLER's role — 'owner' also when they own an ancestor team, null when not a member | routers/teams.py:84-89; models/teams.py:202-205 |
| Joinable | `GET /api/v1/teams/joinable` → BARE list of public teams the caller may join | routers/teams.py:117-120 |
| Members | `GET /id/{id}/members?query=&page=` → the ONLY wrapped response `{items,total}` of {id,name,email,role} (TeamMemberListResponse) | routers/teams.py:135-142; models/teams.py:214-223 |
| TIMESTAMP NOTE | created_at/updated_at are epoch SECONDS (`int(time.time())`) — NOT the ns unit of automations/calendar; `epochToMillis` normalizes by magnitude | models/teams.py:344, :560, :629 |
| Create | `POST /create` — TeamForm{name*, identifier?, description?, parent_id?, is_private? (default True), permissions?, data?, meta?}; identifier pattern `[A-Z][A-Z0-9_]{1,9}`; 401 unless the caller holds the create permission | models/teams.py:147-148, :151-199; routers/teams.py:91-111 |
| Update | `POST /id/{id}/update` — TeamForm FIELDS-SET (`model_fields_set` — only sent fields apply); a non-owner may send ONLY the permission openings owners expose (manage_team/manage_pins/manage_members → 401 otherwise) | routers/teams.py:196-227; models/teams.py:625-635 |
| Members add | `POST /id/{id}/members/add` — UserIdsForm{user_ids: []} → TeamResponse; invited rows never count until joined (JOINED filter) | routers/teams.py:76-77, :238-251; models/teams.py:123 |
| Members remove | `POST /id/{id}/members/remove` — UserIdsForm → **Optional[TeamResponse]** — a BARE `null` body is legitimate (FastAPI Optional); a member may remove THEMSELVES (leave) without manage_members, owners remove owners | routers/teams.py:264-289, :273-276 |
| Roles | `POST /id/{id}/members/role` — MemberRoleForm{user_ids*, role: member\|owner} → TeamResponse; owner-only | routers/teams.py:80-81, :291-313 |
| Join | `POST /id/{id}/join` — NO body; anyone who can see a public team joins it | routers/teams.py:253-262 |
| Member picking | `GET /api/v1/users/search?query=&page=` — EVERY verified user (the admin-only `GET /api/v1/users?query=` is NOT usable by owners) → `{users,total}` of UserInfoResponse {id,name,email,role} | routers/users.py:170-195, :88-96; models/users.py:327-337, :351-353 |

Beacon deltas: `core/api/TeamsApis.kt` (teams/archived, joinable, members,
create, update, members add/remove/role, join, searchUsers; the remove decode
maps a bare `null` body to null instead of trusting a serializer);
`feature/surfaces/TeamsScreen.kt` (own `TeamsViewModel`; team list + Joinable
section with a Join button; full-screen detail overlay — member rows with
role labels, owner-only Promote/Demote + Remove, Leave on the caller's own
row; add-member picker rides `/users/search`). Sidebar/rail rows are gated by
`features.enable_teams` (hidden when false); the route is `surface/teams` and
refreshes on resume like the other drawer surfaces.

## Skills surface (2026-12-17, gap-analysis Phase 5 B7)

Wire proof verified against the open-webui clone (v0.14.0 line) at
/home/deck/open-webui; every Beacon delta below cites these lines.

| Item | Evidence | file:line |
| --- | --- | --- |
| Mount + gate | skills router mounted at `/api/v1/skills` with NO global gate — access is PER-USER: the workspace permission `skills` (`USER_PERMISSIONS_WORKSPACE_SKILLS_ACCESS`, config default FALSE); the web gates its Workspace skills tab with `role === 'admin' \|\| permissions.workspace.skills` | main.py:822; config.py:1814-1815, :2033; Workspace.svelte:56 |
| Client-visible gate | the session payload carries the resolved permission dict: `'permissions': user_permissions` (nested `{workspace:{skills,...}}` via get_permissions) | auths.py:256; access_control/__init__.py:47-67 |
| List | `GET /api/v1/skills/` → BARE `list[SkillUserResponse]`; the `query` filter is applied CLIENT-side. `GET /list` → the WRAPPED `SkillAccessListResponse {items,total}` (30/page) whose rows carry `write_access` — the list route is the one to ride | routers/skills.py:55-75, :77-135; models/skills.py:90-96, :118-125 |
| Detail | `GET /id/{id}` → `Optional[SkillDetailResponse]` = the list row + `content` (the list rows carry NO content) | routers/skills.py:289-333; models/skills.py:94-96 |
| Create | `POST /create` — SkillForm{id*, name*, description?, content?}; the server SLUGS the id (lowercase, spaces→'-', `[a-z0-9_-]+` enforced, 400 otherwise); 401 unless the caller holds `workspace.skills` OR `workspace.skills_import` | routers/skills.py:212-236, :219-226; models/skills.py:103-116 |
| Update | `POST /id/{id}/update` — SkillForm again (id included in the body); `exclude_unset` — only sent fields apply; write grant or owner or admin | routers/skills.py:334-392, :365 |
| Toggle | `POST /id/{id}/toggle` — NO body parameter at all → `Optional[SkillModel]` | routers/skills.py:457-507 |
| Delete | `DELETE /id/{id}/delete` → bare bool body — decode it, never trust the 200 | routers/skills.py:508-549 |
| Files | `GET /id/{id}/files` → `{version_id, files:[{path,size,encoding}]}` (summaries only) | routers/skills.py:550-563; utils/skill_files.py:345-346 |
| TIMESTAMP NOTE | created_at/updated_at are epoch SECONDS (`int(time.time())`) — NOT the ns unit of automations/calendar; `epochToMillis` normalizes by magnitude | models/skills.py:198-199, :58-59 |

Beacon deltas: `core/api/SkillsApis.kt` (list/detail/files/create/update/
toggle/delete; toggle posts an EMPTY body — the route takes no form_data;
delete decodes the bool). `feature/surfaces/SkillsScreen.kt` (own
`SkillsViewModel`; list with Active/Inactive labels; full-screen detail
overlay — content + file list; Toggle/Edit/Delete gated by the server's own
`write_access` verdict; the create dialog slugs the id client-side to match
routers/skills.py:230-236 so the stored id is predictable). The Workspace
screen shows a "Skills" section gated by the PER-USER permission —
`SessionUser.permissions.workspace.skills` (auths.py:256), same rule as the
web (Workspace.svelte:56); the route is `surface/skills` and refreshes on
resume like the other surfaces.

## Activity feed (2026-12-17, gap-analysis Phase 6 B2)

Wire proof verified against the open-webui clone (v0.14.0 line) at
/home/deck/open-webui; every Beacon delta below cites these lines.

| Item | Evidence | file:line |
| --- | --- | --- |
| Mount + gate | activity router mounted at `/api/v1/activity` with NO config gate — always available to any verified user | main.py:807; routers/activity.py:52 (`get_verified_user`) |
| Read | `GET /?limit=&show=&actor=&sort=` → `{items, more_waiting}` (NOT wrapped in `{data}`); `limit` 1..50 (server-default 5); `show` a KINDS key; `actor` me/people/agents; `sort=last_activity` collapses one row per object | routers/activity.py:51-56, :585; :117-128 (`latest`/limit path) |
| Item shape | `{id: "<type>:<object_id>:<ts>:<actor_id>", type: "<kind>.<verb>", created_at, actor{type,id,name?}, object{type,id,title?,number?}, target (nullable), data{}, count}`; consecutive identical (type,actor,object) runs COLLAPSE into one row with `count > 1` | routers/activity.py:34-45, :565-571 |
| Actor names | user actor dicts start BARE (`{type,id}`) — names are filled at the END of the request by joining the users table; a resolved miss leaves `name` empty. Model actors carry `name` inline | routers/activity.py:47-48, :132-133, :575-578 |
| Verb set | exactly 20 quoted literals (grepped): chat.created/replied/working/waiting/failed/wrote/shared, automation.ran/failed, task.created/updated, channel.posted/added/pinned, comment.created, note.created, calendar.scheduled/answered, knowledge.created/file_added, team.added | routers/activity.py:191-199, :262-263, :280-531 |
| KINDS | show keys → type prefixes: chats/automations/tasks/channels/comments/notes/calendar/knowledge/workspace/teams; a row is kept when `show is None` or its prefix matches | routers/activity.py:17-28, :544-547 |
| TIMESTAMP NOTE | units are MIXED: comments/messages/notes/calendar events and runs are NANoseconds; chats/tasks/channels/teams/knowledge/workspace are seconds — the `// NS` divisions confirm the intent; `epochToMillis` normalizes by magnitude | routers/activity.py:30-31, :449, :459, :474 |

Beacon deltas: `core/api/ActivityApis.kt` (list with limit/show/actor/sort
filters; timestamps kept RAW — the mixed units are the server's, not a
decode bug). `feature/surfaces/ActivityScreen.kt` (own `ActivityViewModel`;
read-only feed; kind filter chips mirror the KINDS keys; verb/actor/object/
count labels are pure rules with a capitalized-tail fallback so schema
velocity renders instead of crashing). NO config gate — the row is always
visible, only the user's Settings→Sidebar toggle hides it (same rule as the
Chats row). The route is `surface/activity` and refreshes on resume like the
other surfaces.

## Comments (2026-12-17, gap-analysis Phase 6 B8)

Wire proof verified against the open-webui clone (v0.14.0 line) at
/home/deck/open-webui; every Beacon delta below cites these lines.

| Item | Evidence | file:line |
| --- | --- | --- |
| Mount + gate | comments router mounted at `/api/v1/comments`; gate `comments.enable` (default FALSE) surfaces as `features.enable_comments` in `/api/config` | main.py:811, :2423, :2542; config.py:2196 |
| Resource types | `ResourceType = model/knowledge/prompt/skill/tool/note/chat/task` | models/comments.py:12 |
| List | `GET /?resource_type=&resource_id=&cursor=&limit=&anchored=` → `{items, next_cursor, total}`; `limit` 1..50 (default 20); cursor is opaque `"<created_at_ns>:<id>"` | routers/comments.py:146-170 |
| Context | `GET /context?resource_type=&resource_id=` → `{resource_type, resource_id, title}`; title falls back name → id | routers/comments.py:74-83; utils/comments.py:98-104 |
| Mentions | `GET /mentions?…&query=` → BARE `[{id, name}]`, capped at 20, each candidate re-checked for resource visibility | routers/comments.py:85-119 |
| Create | `POST /` CommentForm{content*, temp_id?, resource_type*, resource_id*, target_type?, target_id?, anchor?} → the comment; temp_id is a caller UUID echoed as the id and de-duplicated (409 on collision); rate-limit 30/60 | routers/comments.py:33-37, :171-222 |
| Replies | `GET /{id}/replies` → `{items, next_cursor}` (limit ≤100; 422 when the id is itself a reply); `POST /{id}/replies` CommentReplyForm{content*, temp_id?, reply_to_id?}; reply_to_id must reference the starting comment or one of its replies else 422 | routers/comments.py:233-246, :248-306, :279-281 |
| Edit | `PATCH /{id}` CommentUpdateForm{content*, etag*} → the comment; author-only (403), stale etag 409 | routers/comments.py:308-351, :326-327 |
| Delete | `DELETE /{id}?etag=` → BARE bool; author/resource-owner/admin (403), stale etag 409. SOFT delete: user_id nulled and content emptied, but the row survives so replies and quotes stay mounted (:369-377) | routers/comments.py:353-388, :365-366 |
| Reactions | `PUT /{id}/reactions` ReactionForm{name} → BARE bool (re-reacting the same name idempotent); `DELETE /{id}/reactions?name=` → BARE bool; name is any 1..100-char string | routers/comments.py:390-441, :404-409 |
| Comment row | every Comment column + `etag` (= str(updated_at), the edit/delete token) + `user{id,name,profile_image_url}|null` + `reply_count` + `latest_reply_at` + `reactions[{name,count,reacted}]` (reacted = the CALLER's) + `can_edit` + `can_delete` | models/comments.py:89-138, :117, :120-127 |
| TIMESTAMP NOTE | created_at/updated_at/deleted_at/latest_reply_at are all NANoseconds (`time.time_ns()`) — `epochToMillis` normalizes by magnitude | routers/comments.py:182, :276, :363 |
| Live | socket `events` frame `comments:changed {resource_type, resource_id}` — Beacon does not fold it yet; the panel re-syncs on bind/refresh | (web parity only) |

Beacon deltas: `core/api/CommentsApis.kt` (all routes; BARE bodies, no
`{data}` wrapper; etag kept per row and replayed verbatim).
`feature/comments/CommentsPanel.kt` — `CommentsViewModel` + panel gated by
`features.enable_comments` AND an existing chat; the chat topbar 💬 action
opens a full-screen overlay bound to `resource_type "chat"` (the web embeds
the same panel in chat tabs, Tabs.svelte:2453; Task.svelte:344 is the
`"task"` twin). Rules are pure and tested: soft-delete rows read
"(deleted)" instead of vanishing, reaction chips are optimistic ±1 with a
silent re-sync correction, relative time normalizes ns→ms. Edit sends the
etag in the FORM body; delete/reactions send it as a QUERY param — the
server mixes them deliberately (:326-327 vs :365-366).

## Notifications inbox (2026-12-17, gap-analysis Phase 6 B9)

Wire proof verified against the open-webui clone (v0.14.0 line) at
/home/deck/open-webui; every Beacon delta below cites these lines.

| Item | Evidence | file:line |
| --- | --- | --- |
| Mount + gate | notifications router mounted at `/api/v1/notifications`; gate `notifications.enable` (default **TRUE**) surfaces as `features.enable_notifications` in `/api/config`; every route 404s while the gate is off | main.py:817, :2424, :2543; config.py:2197; routers/notifications.py:35-37 |
| List | `GET /inbox?cursor=&limit=` → `{items, next_cursor}`; `limit` 1..50 (default 20); cursor is opaque `"<created_at>:<id>"` from the previous page; an unparseable cursor 422s | routers/notifications.py:52-67, :70-79 |
| Count | `GET /inbox/count` → `{count}` — UNSEEN rows only (`seen_at IS NULL`) | routers/notifications.py:81-90 |
| Open | `POST /inbox/open` (no form) → the page PLUS `count`/`acknowledged_count`/`acknowledged_at` and an `is_new` flag on freshly-acknowledged rows. One UPDATE stamps `seen_at=now` on every currently-unseen visible row — NO timestamp watermark, so a late commit with an older `created_at` stays unseen | routers/notifications.py:93-122, :101-103, :117-118 |
| Read | `PATCH /inbox/{id}` → the hydrated row; coalesces `seen_at` AND `read_at` (already-read rows keep their stamps); 404 when the row is not visible to the caller | routers/notifications.py:124-146, :131-136 |
| Row shape | every Notification column (`id/user_id/event_type/event_key/actor_type/actor_id/resource_type/resource_id/object_type/object_id/data/seen_at/read_at/created_at/updated_at`) + `actor{id,name}|null` + `title` + `preview` (≤300-char content preview for comment/message/chat_message rows) + `is_new` (open answer only) | models/notifications.py:15-27; utils/inbox.py:342-346, :358-368; routers/notifications.py:117-118 |
| TIMESTAMP NOTE | `hydrate()` STRINGIFIES every epoch field — `created_at`/`updated_at`/`seen_at`/`read_at` are STRINGS of NANoseconds (`time.time_ns()`) so JS cursors stay exact. The DTO keeps them raw `String?`; the UI parses | utils/inbox.py:364-368 |
| Event types | exactly 10: comment.created/replied/mentioned, channel.mentioned/replied, chat.mentioned, calendar.alert_triggered, automation.run_failed, task.assigned, system.announcement. Per-type `data` payloads: `{model_name, message_id}` (chat mention), `{message}` (announcement — preview is EMPTY for it), `{number}` (task), `{start_at}` (calendar), etc. | models/notifications.py:53-81 |
| Live | socket `events` frame `notifications:changed` — Beacon does not fold it yet; the surface re-syncs the count on resume | models/notifications.py:84-91 |
| Targets (NOT implemented) | `/targets` CRUD + `/targets/{id}/test` are gated by `ui.enable_user_webhooks` + the `features.webhooks` permission — NOT by `notifications.enable`; webhook management is out of the inbox scope | routers/notifications.py:157-226 |

Beacon deltas: `core/api/NotificationsApis.kt` (all four inbox routes; BARE
bodies, no `{data}` wrapper; timestamps kept raw strings).
`feature/surfaces/NotificationsScreen.kt` — `NotificationsViewModel` +
surface gated by `features.enable_notifications` (default TRUE) with a
sidebar/rail row + per-row visibility toggle. Web-parity flow (InboxPanel/
InboxHost.svelte): the FIRST resume POSTs `/open` (acknowledges every unseen
row and hands back the fresh page with `is_new` flags — InboxPanel.svelte:
65-82); later resumes re-sync the count only. Tap = `PATCH /{id}` (the read
mark) then navigate for CHAT resources only — channels need a NAME the
payload doesn't carry and non-chat comments have no surface, both stay put
after the read mark (InboxHost.svelte:38-64). Rules are pure and tested:
the 10-label map with actor/model fallbacks, announcement bodies read
`data.message` (preview is empty for them), the unread dot tracks `is_new`
(the /open flag, not `read_at`), and relative time parses stringified ns.

## Apps (2026-12-17, gap-analysis Phase 6 B10)

Wire proof verified against the open-webui clone (v0.14.0 line) at
/home/deck/open-webui; every Beacon delta below cites these lines.

| Item | Evidence | file:line |
| --- | --- | --- |
| Mount + gate | apps router mounted at `/api/v1/apps`; gate `apps.enable` (default **FALSE**) surfaces as `features.enable_apps` in `/api/config`; every route 404s while the gate is off | main.py:808, :2415, :2534; config.py:2156; routers/apps.py:46-47, :65-66; utils/apps.py:237-238 |
| List | `GET /apps` → BARE list of app rows + `connection_status`; admins see every app, non-admins only rows that are `is_active` AND carry an access grant | routers/apps.py:44-55, :51-54 |
| Response shape | `AppResponse {connection_status, id, slug, name, is_active, configured, data, created_at, updated_at}`; `GET /{id}` (ADMIN) adds `access_grants[{principal_type, principal_id, permission}]` | models/apps.py:248-257, :260-261; routers/apps.py:140-156 |
| Secret | `api_key` never leaves the model (`Field(exclude=True)`); `configured` = `bool(api_key)` is the only client-visible trace; `data` strips `connection_token`/`webui_url` | models/apps.py:40; utils/apps.py:229-230 |
| Manifest preview | `POST /manifest/preview` (ADMIN) `{url*, api_key?, app_id?}` → `Manifest{id, name, description, profile_image_url?, public_key, requested_scopes}`; the server BEEPS the app server's manifest endpoint with the key: no key → 400, 401/403 → 400 ("App rejected the API key"), other non-200 → 502, invalid body → 400. Scope literals: exactly 4 (`channels:mentions:read`/`channels:messages:read`/`channels:messages:write`/`channels:read`) | routers/apps.py:61-93, :74-75, :78-79, :80-83, :88-92; models/apps.py:53, :56-62 |
| Create | `POST /apps` (ADMIN) `AppForm{manifest*, url*, api_key*, slug*, granted_scopes*, access_grants?}` → app row; granted scopes must be a subset of the manifest's requested ones (400); duplicate slug 409s; new apps start `is_active=false` | routers/apps.py:98-134, :108-109, :129-132, :116; models/apps.py:217-226 (access_grants default: `[{user, *, read}]`) |
| Update | `PATCH /{id}` (ADMIN) `AppUpdateForm{is_active?, name?, settings?, manifest?, granted_scopes?, access_grants?}`; `is_active=true` is REJECTED 400 — the app must be CONNECTED to enable; a manifest change must keep the same identity `id` and re-review scopes | routers/apps.py:162-197, :167-168, :177-178, :179-182, :193-194 |
| Connect | `POST /{id}/connect` (ADMIN) `AppConnectionForm{api_key?}`; a CHANGED key drops `connection_token`/`installation_id`; no key stored anywhere 400s; answers the app row with `connection_status 'connected'` | routers/apps.py:203-233, :217-218, :220-221, :233 |
| Uninstall | `DELETE /{id}` (ADMIN) → the final app row | routers/apps.py:239-243 |
| Interactions | `POST /{id}/interactions` (VERIFIED-user) `AppInteractionForm{message_id*, action_id*}`; the message must belong to this app (404) and carry the action (400); the server invokes the app server over the signed channel and answers `{type:'ack'}` or the `AppChannelReply` fields PLUS a `message` dict when type is message/update and visibility is channel | routers/apps.py:249-279, :258-259, :262-264; utils/apps.py:567-585, :571-572, :576-584 |
| App message payload | APP messages carry `app_id` + a raw `data` blob whose `app` key holds `{embeds: [...], actions: [...]}` — `Embed{title, description, url, color, author, footer, thumbnail, fields}` and `Action{action_id XOR url (server-enforced), label, context}`; the channel message route answers `MessageUserResponse` (= MessageModel + user, `data` raw) | models/apps.py:124-161, :186-200; models/messages.py:83, :95; routers/channels.py:988; routers/apps.py:261 |
| TIMESTAMP NOTE | `created_at`/`updated_at` are NANoseconds (`time.time_ns()`) — epochToMillis normalizes by magnitude | routers/apps.py:110 |

Beacon deltas: `core/api/AppsApis.kt` — all eight routes (list/details/
preview/create/update/connect/uninstall/interactions; BARE bodies). The api_key
is write-only: `configured` is the only client-visible trace (models/apps.py:40).
`feature/surfaces/AppsScreen.kt` — `AppsViewModel` + READ-ONLY surface gated by
`features.enable_apps` (main.py:2534; server default FALSE config.py:2156) with
a sidebar/rail row + per-row visibility toggle; rows show name/slug, the
connection·active·configured status line, and the manifest description +
granted scopes read from the raw `data` blob with schema-velocity-safe rules.
The admin management flows (preview/create/connect/update/uninstall) stay on
the web (Settings/Apps.svelte) — the API layer carries them so the wire is
exercised and fixture-tested. Channel messages (B10 interactions):
`ChannelMessageRow` gained `app_id`/`data`; `ChannelChatScreen` renders the
"App" marker + embed card + action chips (web parity Message.svelte:562, :708)
— `action_id` chips POST the interaction via `SurfaceWriteViewModel.interact`
and refetch the channel (the reply may create a channel-visible message),
`url` chips open the browser.

## Sessions (2026-12-17, gap-analysis Phase 6 B11)

Wire proof verified against the open-webui clone (v0.14.0 line) at
/home/deck/open-webui; every Beacon delta below cites these lines.

| Item | Evidence | file:line |
| --- | --- | --- |
| Mount + gate | the sessions router RIDES the auths router (`include_router(sessions.router, prefix='/sessions')`), auths mounts at `/api/v1/auths` — so every route lives under `/api/v1/auths/sessions`; gate `features.auth_sessions` is HARDCODED True on v0.14.0+ (pre-0.14 servers omit the key → null → row hidden) | auths.py:93; main.py:802, :2497 |
| List | `GET /auths/sessions` → BARE list of LIVE sessions, newest first; only rows with a `refresh_token_id` AND `expires_at > now` (an expired or never-exchanged login request never appears) | routers/sessions.py:263-265; models/auth_sessions.py:76-95, :83-84, :86 |
| Response shape | `{id, created_at, updated_at, expires_at, name}` — `data.name` is the ONLY client-visible field; the `refresh_token_id` and the encrypted token never ride the wire | models/auth_sessions.py:88-94, :92 |
| Revoke | `DELETE /auths/sessions/{id}` → `{status: true}`; 404 when the session is not the caller's (or already gone) | routers/sessions.py:310-314 |
| OAuth disconnect | `DELETE /auths/oauth/sessions/{provider}` → `true`; 404 when no session exists for that provider; the provider is a PATH segment that may contain `:` (e.g. `mcp:server-id`) — encoded like the web's `encodeURIComponent` | routers/auths.py:1051-1075; IntegrationsMenu.svelte:795 |
| Native-client flows | `POST /auths/sessions` (create), `/requests`, `/exchange`, `/refresh`, `/{id}/authorize` — the PKCE loopback sign-in for native clients; Beacon signs in with a plain token today, so these ride the API layer for the wire tests but the surface only lists + revokes | routers/sessions.py:144-155, :157, :174, :214, :276 |
| TIMESTAMP NOTE | `created_at`/`updated_at`/`expires_at` are epoch SECONDS (`int(time.time())`) — epochToMillis normalizes by magnitude (unlike the ns apps/calendar surfaces) | models/auth_sessions.py:47 |

Beacon deltas: `core/api/SessionsApis.kt` — list / revoke / deleteOAuthSession
(BARE bodies; the provider path segment is URLEncoder-encoded). The native-client
sign-in flows (create/requests/exchange/refresh/authorize) stay on the wire for
fixture tests; the mobile surface only lists + revokes.
`feature/surfaces/SessionsScreen.kt` — `SessionsViewModel` + surface gated by
`features.auth_sessions` (main.py:2497) with a sidebar/rail row + per-row
visibility toggle; rows show the client-chosen name (blank → "Unnamed session"),
the created · expiry status line (relative under a week, localized date past it),
and a Revoke action that DELETEs the session and drops the row. Pure rules
tested: the relative-time branches with a pinned clock, the blank-name fallback,
and the status-line join.

## Password change (2026-12-17, gap-analysis Phase 6 B12)

Wire proof verified against the open-webui clone (v0.14.0 line) at
/home/deck/open-webui; every Beacon delta below cites these lines.

| Item | Evidence | file:line |
| --- | --- | --- |
| Route | `POST /api/v1/auths/update/password` `UpdatePasswordForm{password*, new_password*}` → `bool` (response_model=bool) | auths.py:330-334; models/auths.py:189-191 |
| Current password | verified FIRST against the session user's hash (400 `INCORRECT_PASSWORD` on a mismatch); a missing session 400s `INVALID_CRED` | auths.py:340-346, :369-373 |
| New password | passes `validate_password` (400 on a weak/invalid one); hashed then stored | auths.py:351-356 |
| Auth changed | a concurrent auth change 409s "Authentication changed. Please sign in again." | auths.py:357-358 |
| Trusted-header mode | 400 `ACTION_PROHIBITED` — the reverse proxy owns passwords | auths.py:337-338 |
| On success | `disconnect_user_sessions` + publish `AUTH_PASSWORD_CHANGED`; the issued session is stale — the web signs out and returns to login | auths.py:360-367; UpdatePassword.svelte:33-40 |
| Gate | `ui.enable_password_change_form` surfaces as `features.enable_password_change_form`; server default **TRUE** | main.py:2516; config.py:1727, :3336 |

Beacon deltas: `core/api/OwuiApi.kt` — `updatePassword(password, newPassword)`
posts `{password, new_password}` and decodes the bool.
`feature/settings/SettingsViewModel.kt` — reads the gate from `/api/config`
into `UiState.passwordChangeGate` and adds `changePassword(current, new,
onResult)`; on success it signs out (web parity — the session is stale).
`feature/settings/SettingsScreen.kt` — a gated "Change password" row in the
Account card opens `PasswordChangeDialog` (current + new + confirm fields, a
client-side match check via the pure `passwordFormError` rule, then submit).

## Encrypted channels (2026-12-17, gap-analysis Phase 6 B13)

Wire proof verified against the open-webui clone (v0.14.0 line) at
/home/deck/open-webui; every Beacon delta below cites these lines.

| Item | Evidence | file:line |
| --- | --- | --- |
| Gate | `channels.encryption.enable` surfaces as `features.enable_encrypted_channels` | main.py:2533; config.py:3359 |
| Relay transport | Socket.IO `encryption:<action>` emits (one handler per action) + `encryption:event` receives; NOT a {data:{type}} envelope — raw {kind, sender, packet, ...view, sequence} | socket/encryption.py:112-116, :169-178 |
| Eligibility | authorize requires websocket transport + authenticated user + channel `type == 'dm'` OR private group + membership | socket/encryption.py:117-130 |
| Discovery | `encryption:status` {channel} → {ok, available, session} — a live session with a host key decides join-vs-start | socket/encryption.py:361-366 |
| Reserve | `start` requires no state; `join` requires the session id + a host key; ack carries {ok, participation, ...view} | socket/encryption.py:281-308 |
| Bind | key must base64-decode to EXACTLY 32 bytes (AES-256); a joiner's bind ALSO sends its key as `packet` → the host receives a `candidate` event and admits | socket/encryption.py:304-317 |
| Admit | host-only `packet` kind='admit' {target, welcome}; joiners are un-admitted until then; mls packets forward to ADMITTED members except the sender | socket/encryption.py:322-338 |
| Packet cap | MAX_PACKET = 1 MiB; `packet()` requires non-empty base64 | socket/encryption.py:27, :40-46 |
| Ended | relay failure emits `encryption:event` {kind:'ended'} to the sid | socket/encryption.py:395-401 |
| Web client | `Conversation` + `canUseEncryption` (gate + role/permission check); crypto runs in a VENDORED WASM Session (MLS welcome/candidate/admit/mls kinds) | src/lib/encryption/client.ts:46-56, :76+; vendor/encryption_bg.wasm; worker.ts |
| Web entry | "Join encrypted chat" → /channels/{id}/encrypted, gated by canUseEncryption | Channel.svelte:596-601 |

Beacon deltas: `core/encryption/E2eeCrypto.kt` — the symmetric core ported
from the WASM Session: per-member 32-byte AES-256 key, AES-GCM message
packets (`base64(iv ‖ ciphertext+tag)`, random IV per packet).
`core/network/socket/OwuiSocket.kt` — `encryption:event` handler
(`encryptionEvents` SharedFlow) + `emitEncryption(action, data, ack)` (the
relay RETURNS a dict per action; the Java client's Ack carries it).
`feature/surfaces/EncryptedChannelScreen.kt` — EncryptedChannelViewModel
drives the full relay flow (status → start/join → bind → candidate/admit →
welcome → mls packets) with a participation→key map; the screen renders the
participant strip, decrypted messages, and the "aren't saved" notice.
`feature/surfaces/SurfaceWriteScreens.kt` — ChannelChatScreen gains a gated
lock action (the web's "Join encrypted chat" affordance).
`feature/surfaces/SurfaceViewModel.kt` — `encryptedChannelsGate` from
`features.enable_encrypted_channels`. `MainActivity.kt` — the
`channel/{id}/encrypted` route.

## Playground (2026-12-17, gap-analysis Phase 6 B15)

Wire proof verified against the open-webui clone (v0.14.0 line) at
/home/deck/open-webui; every Beacon delta below cites these lines.

| Item | Evidence | file:line |
| --- | --- | --- |
| Surface | `/playground` (+ `/completions`, `/images`) — three tabs Chat / Completions / Images | src/routes/(app)/playground/+layout.svelte; Playground.svelte:60-90 |
| Gate | the ADMIN role — `$user?.role === 'admin'` (NOT a config flag) | Sidebar.svelte:486-487 |
| Chat tab | ephemeral streaming chat via `POST /api/chat/completions` (the SAME transport as the main chat); messages live in local state only — no Room, no branches | Chat.svelte:109, :347-367 (apis/openai chatCompletion) |
| Completions tab | text completion — one assistant message → streaming | Completions.svelte:44-58 |
| Images tab | `POST /api/v1/images/generations` {prompt} → the uploaded image-file list; 403 when ENABLE_IMAGE_GENERATION is off | images.py:544-551; Images.svelte:87-93 |
| Image row shape | `upload_image` returns `{id, url, name, content_type}`; url is a RELATIVE /api/v1/files/{id}/content path (needs the Bearer header) | images.py:536-540 |

Beacon deltas: `core/api/OwuiApi.kt` — `imageGenerations(prompt)` posts
{prompt} and decodes the url list (rows without a url are skipped).
`feature/playground/PlaygroundViewModel.kt` — the admin gate (user role),
the model picker (non-hidden models), the ephemeral chat/completions streams
(the SAME SSE drain the engine uses, minus branches/Room), and the images
generation. `feature/playground/PlaygroundScreen.kt` — the three-tab screen.
`feature/home/BeaconSidebar.kt` — the Playground row (admin-gated).
`MainActivity.kt` — the `surface/playground` route + activeRow mapping.

## Tether device feed (2026-12-17, gap-analysis Phase 6 B16)

Wire proof verified against the open-webui clone (v0.14.0 line) at
/home/deck/open-webui; every Beacon delta below cites these lines.

| Item | Evidence | file:line |
| --- | --- | --- |
| Endpoint | `WS /api/v1/tether/connect` — one long-lived socket per device | routers/tether.py:34 |
| Gate | `features.tether` = ENABLE_WEBSOCKET_SUPPORT AND (UVICORN_WORKERS == 1 or REDIS_URL) | main.py:2498 |
| Handshake | client sends one `hello` text frame (10 s window): {type, version ∈ {1,2}, window ≥ CHUNK, services, connections, notifications, token, connection_id (UUID), name} | routers/tether.py:40-64 |
| Token rule | the token MUST decode to a session JWT carrying `sid` + `typ: session` — "A renewable human session is required"; API keys rejected; the session row must exist with a refresh token | routers/tether.py:52-59 |
| Name rule | 1–100 chars after trim (server trims) | routers/tether.py:61-64 |
| Replacement | a reconnect with the same `connection_id` closes the old socket 1000 | routers/tether.py:84-85 |
| Ready ack | server replies `{'type':'ready', notifications, window, max_concurrent_streams}` | routers/tether.py:86-88 |
| Close codes | 4001 = ALL server errors — handshake rejection (:100), expired session (:119), catch-all (:173); 1000 = replaced (:85) or redis-refresh failure (:111); 1011 = hub-internal (utils/tether.py:310, :380) | routers/tether.py; utils/tether.py |
| Effect while connected | the device appears as a machine row `tether:<connection_id>` (name = presence name, url `tether://<id>`, auth none) while its session stays renewable | utils/tether.py:558-583 (:571-572) |
| Change broadcast | `changed(user_id)` drops the cached model list + notifies open pages | routers/tether.py:25-31 |
| Stream frames | after `ready`, binary frames: `!I` header-length ‖ header-JSON ‖ data; header ≤4096 B, `stream` = 36-char UUID, `sequence` int ≥0, data ≤ CHUNK (65536, utils/tether.py:20); WINDOW clamps at 4 MiB (:22) | utils/tether.py:110-131 |
| Mid-session updates | JSON text frames update services/connections/name/token (name re-validated 1–100) | routers/tether.py:128-153 |

Beacon deltas: `core/network/tether/TetherClient.kt` — hello build + binary
frame decode (pure), presence/drops/lastCloseCode StateFlows, generation
invalidation against stale callbacks. `core/network/tether/TetherCoordinator.kt`
— lifecycle: connects only when signed in with AuthMethod.Password AND
features.tether (the hello token needs sid+typ=session, so API-key sessions
never connect — hide, don't crash); 4001 → `session.markAuthExpired()` (the M4
401 signal — the re-auth banner drives the reconnect via adoptCredentials →
clearAuthExpired → re-evaluate); 1000/1011/transport drops retry after 10 s
while still signed in + gated; manual disconnect never retried.
`BeaconApp.kt` — @Inject anchor (self-starting, like SessionStore).
`SurfaceViewModel.tetherGate` carries features.tether. B16 scope: feed live +
present ONLY — serving http-open/ws-open/stdio-open stream frames FROM the
phone is machine work (B17+); unsolicited request frames are log-only (the
caller times out — documented, not a crash).

## Machine desktop & browser streaming (2026-12-18, gap-analysis Phase 6 B17)

The machine server is the EXTERNAL open-terminal bridge (GitHub
`open-webui/open-terminal`; binary at ~/.local/bin/open-terminal, source NOT in
the open-webui clone). The definitive spec is therefore the web client in the
open-webui clone + the GitHub source (tarball extracted at
/tmp/opencode/open-terminal-main). Every Beacon delta below cites these lines.

| Item | Evidence | file:line |
| --- | --- | --- |
| Feature probe | per machine `GET {prefix}/{sid}/api/config` → `features.terminal !== false` = terminal, `features.desktop === true` = desktop, `features.browser === true` = browser, `features.git === true` = git; probe FAILURE hides ALL entries; MISSING `features` keeps terminal default-shown | Tabs.svelte:1875-1891; index.ts:112-133 |
| Machine target | `baseUrl = {WEBUI_API_BASE_URL}/machines/{encodeURIComponent(selector)}`; headers `Authorization: Bearer {jwt}` + optional `x-terminal-user-id`/`x-session-id`/`x-terminal-model-id` | socket.ts:38-64; machines.py:816-848 |
| WS endpoints | `/{sid}/events`, `/{sid}/desktop/stream`, `/{sid}/desktop/audio`, `/{sid}/execute`, `/{sid}/execute/{pid}/status`, `/{sid}/api/terminals/{sid}` | machines.py:884-911 |
| WS auth (terminal/desktop) | FIRST message `{...resume, type:'auth', instance_user_id?, model_id?, token:<jwt trimmed>, chat_id:''}` on open; server 10 s timeout → 4001. Close codes: 4001 auth dead, 4003 tools disabled, 4004 machine not found, 1013 tether offline | socket.ts:38-64; machines.py:816-848 |
| Catch-all HTTP proxy | `/{server_id}/{path:path}` proxies everything else to the machine server | machines.py:589 |
| Desktop frames header | BIG-endian: JPEG rect = `!6H`(width,height,left,top,w,h)+JPEG; JPEG "full picture" = full-size rect (`0,0,width,height`); H.264 = `!7H`(width,height,0,0,0,0,configLength)+config+frame. `<13` bytes → Invalid; dims >8192 or rect overflow → Invalid; w==0&&h==0 → H.264 (needs ≥14 bytes) | frames.py:172,186,190; video.py:51 |
| Frames h264 ack | server starts `h264 = False`; each `frameAck` carries the viewer's capability. Beacon has no WebCodecs → always acks `{type:'frameAck', window:3, h264:false}` → server sends JPEG only (H264Full parsed but consumer skips — mirrors FrameCanvas `if (!h264) return`) | native.py:485,523-524 |
| Frames input | `{type:'mouse', x, y, buttons (bitmask 1=left,2=right,4=middle), deltaX, deltaY, scrollX, scrollY}`; `{type:'key', code:<DOM code>, down}`; `{type:'paste', text, shift}`; `{type:'release'}`; `{type:'frameAck', window:1..3, h264}` | native.py:31-34 |
| Browser sessions | `POST {prefix}/{sid}/browser/sessions {url}`; if `chrome_available && mode != 'chrome'` PATCH `mode:'chrome'`, on failure PATCH back `mode:'proxy'`; if the reset ALSO fails → Beacon returns null. Machine server `payload()` HARD-CODES `mode:'chrome', chrome_available:true` — the proxy-mode PATCH path never fires on current servers | browser/router.py:102 |
| Browser view WS | `/{sid}/browser/view/{sid}/{browser_token}/{kind}`, kind ∈ ws/stream/vnc; URL-token auth BEFORE accept (NO first-message auth); 403 → close 4001. `browserViewUrl` keeps http(s) scheme; WebSocket constructor flips http→ws | machines.py:481-500 |
| Chrome WS protocol | on open client sends `frames`, `quality {quality}`, `visibility {visible}`, `viewport {width,height,mobile}`; server sends `{type:'state', url, title, error, canGoBack, canGoForward, transport}` on accept + every change; then binary JPEG rect packets (ack-gated — client must `frameAck {window:3}` after each) when binary_frames, else JSON `{type:'frame', data:base64}` (no ack). Commands: frames/frameAck/navigate/back/forward/reload/visibility/viewport/quality/mouse/key/paste. Close 4000 → "Browser opened in another viewer."; other 4xxx → "Browser session expired. Reopen this tab." — NO retry. Other close: retry ≤3, delay min(1000·2^(n-1), 10000). Connection timeout 15 s | chrome.py stream(); ChromeBrowser.svelte:106-112,203-215,229-243 |
| Chrome transport | `transport` = "vnc" if host.display else "frames" | chrome.py:653 |
| Chrome viewport/quality | viewport clamps 240..2560 × 200..2160; quality low=40/balanced=65/crisp=90 | chrome.py:842-843,873 |
| Chrome VNC fallback | when `state.transport === 'vnc'` → SECOND WS `{viewUrl}/vnc` → RFB; qualityLevel {low:4,balanced:6,crisp:9}; ≤3 retries at 2000 ms; 15 s timeout. The /stream socket stays open (keeps carrying state updates) — browser needs TWO MachineSocket instances | ChromeBrowser.svelte:57-105 |
| Desktop RFB auth | runs WITHOUT credentials (default password empty, genDES all-zero key); novnc viewer settings scaleViewport=true, resizeSession=false, qualityLevel=6 | Desktop.svelte:110 |
| Desktop audio | `/desktop/audio` WS → binary webm/opus chunks → MediaSource SourceBuffer; button shown only when `audio === true`. Beacon: DEFERRED for first cut | DesktopAudio.svelte |
| Proxy mode = LEGACY | open-terminal CHANGELOG 0.19.3 "Proxy mode has been removed." The `/frame/` proxy-page route is NOT found in either server — the iframe `browserFrameUrl` path is dead code. Beacon browser first cut = chrome WS stream only; proxy-mode WebView deferred | CHANGELOG.md:23 |
| Browser session lifecycle | create on bind (reuse across retries — the Chrome tab outlives a dropped stream); DELETE on `onCleared` (tab-close semantics) so the server doesn't accumulate Chrome tabs; fire-and-forget on a fresh `CoroutineScope(Dispatchers.IO)` | Tabs.svelte:556-561 |
| Address parsing | scheme detection (`^[a-z][a-z\d+.-]*:` minus host:port), local-host default (http), relative resolution against current URL, http/https + no-credentials validation | Browser.svelte:120-131 |
| URL bar / status | history back/forward + reload + address field; error line then status line; address bar syncs with page URL unless the user is editing it | Browser.svelte:292-337,409-415,431 |
| Mouse events | mousedown → `mousePressed`, mouseup → `mouseReleased`, mousemove → `mouseMoved`; modifiers bitmask 1 alt / 2 ctrl / 4 meta / 8 shift | ChromeBrowser.svelte:323-326,138-139 |

Beacon deltas: `core/api/MachinesApi.kt` — machineFeatures/desktopInfo/
browser-session CRUD + machineSocketUrl/browserViewUrl/frameUrl (pure
companions; `escape()` uses java.net.URLEncoder, NOT android.net.Uri).
`core/network/machine/MachineSocket.kt` — one-attempt WS client exposing the
definitive close code; FirstMessage vs UrlToken auth; scheme flip ONLY at
request construction. `core/network/machine/DesktopFrame.kt` — BE-header frames
parser (JpegRect/H264Full/Invalid). `core/rfb/` — RfbClient (transport-agnostic
handshake + message loop, novnc-exact goback/rewind), RfbDes (DES-ECB/NoPadding
with per-byte bit-reversed key bytes — novnc genDES legacy-des lineage),
RfbStream/RfbDisplay/RfbZlib/RfbEncodings/RfbDecoders. `feature/terminal/` —
DesktopViewModel/DesktopScreen (VNC + frames dispatch, reconnect 250→5000
doubling / 4xxx fatal, touch→mouse, keyboard via onPreviewKeyEvent),
BrowserViewModel/BrowserScreen (chrome WS stream + VNC fallback, two sockets via
`javax.inject.Provider<MachineSocket>`, session DELETE-on-clear, address
parsing, viewport = container dp), DesktopCanvas (Bitmap-backed RfbDisplay +
frames drawJpeg), DesktopKeys (Android-keycode → DOM-code/keysym map +
soft-keyboard fallback), BrowserKeys (DOM key/code + Windows VK projection),
and TerminalShellClient/TerminalShellScreen (the B18 shell client and native
shell surface). Desktop audio and proxy-mode WebView remain deferred.

### Desktop/browser input and frame hardening (2026-12-27)

| Item | Verified behavior | Proof (open-webui clone) |
| --- | --- | --- |
| Chrome keyboard | Send DOM `key` and `code`, the browser's Windows `keyCode` as `windowsVirtualKeyCode`, and modifier bits 1 alt / 2 ctrl / 4 meta / 8 shift. A keyDown carries one-character `text` only without Ctrl/Meta; Enter uses `\r`, Space uses ` `, and Ctrl/Meta editing shortcuts may carry `commands`. Ctrl/Meta+V is left to the remote editor. | `ChromeBrowser.svelte:138-139,156-191,307-312` |
| Pointer masks | Chrome/frames use DOM `event.buttons`: 1 left, 2 right, 4 middle, 8 back, 16 forward. Beacon keeps that mask for frames/Chrome and converts right/middle and extended bits only at the RFB boundary. | `ChromeBrowser.svelte:140-153,323-326`; frames input `native.py:31-34` |
| Browser retry | Every connection attempt gets a fresh 15 s timeout. Failed attempts count toward the three-attempt cap; reconnect delay is `min(1000 * 2^(attempts-1), 10000)` ms. | `ChromeBrowser.svelte:195-200,230-241,255-276` |
| Frame rectangles | The protocol canvas is `width × height`; a decoded JPEG is drawn at `(x,y,w,h)`, including a partial first rectangle. H.264 config lengths beyond the packet are invalid input, not an exception. | `FrameCanvas.svelte:3-21`; packet shapes `frames.py:172,186,190`, `video.py:51` |
| URL elicitation | The web opens the anchor and acknowledges `{action:'accept'}` from that user action. Beacon validates HTTP(S), launches `Intent.ACTION_VIEW`, and acknowledges only after a successful launch. | `ElicitationDialog.svelte:62-70` |

The corresponding regressions are in `BrowserKeysTest`, `TerminalPointerTest`,
`BrowserViewModelTest`, `DesktopFrameTest`, `DesktopCanvasTest`,
`MachineSocketTest`, `TerminalShellKeysTest`, and `ChatViewModelSendTest`.
Embed arrays, including an explicit empty array, remain authoritative clears;
see the structured MCP embed section below.

## Misc gates: watermark, community sharing, active-user count (2026-12-18, gap-analysis Phase 6 B18)

B18 is a grab-bag of seven `/api/config`-gated sub-features. Three are
mobile-relevant and land here; four are web-only or no-ops for a phone client
and are deferred (documented below). All gates were already decode-and-held in
`ProtocolDtos.Features` (main.py:2495-2582); B18 consumes them.

| Item | Evidence | file:line |
| --- | --- | --- |
| Watermark | `ui.response_watermark` — appended to EVERY response's text (`text = ${text}\n\n${watermark}`) | main.py:2642; ResponseMessage.svelte:261-262 |
| Community sharing | gate `ui.enable_community_sharing`; the web opens `openwebui.com/chats/upload` in a new tab + postMessages the chat | ShareChatModal.svelte:42-52 |
| Active-user count | `GET /api/usage` → `{model_ids, user_count}`; 403 when `enable_public_active_users_count` is off AND not admin; the web shows it in the UserMenu when `enable_public_active_users_count \|\| role === 'admin'` | main.py:2835-2856; UserMenu.svelte:104,159 |

Beacon deltas:
- **Watermark** — `UiConfig.response_watermark` decoded; `ChatViewModel.watermarkFlow`
  rides the /api/config fetch into `UiState.watermark`; `MessageBody` renders it
  as a quiet footer line under every assistant response (hidden when unset).
- **Community sharing** — `ChatActions.onShareCommunity` + a gated "Share to
  community" menu item (shown only when `enable_community_sharing == true`);
  `ChatViewModel.shareCommunity()` opens `openwebui.com/chats/upload` via an
  ACTION_VIEW intent (the web's postMessage chat hand-off is web-only — mobile
  rides the community site's own upload form).
- **Active-user count** — `OwuiApi.usage()` (null on any failure incl. the 403);
  `SettingsViewModel` fetches it in init and folds it into `UiState.serverUsage`;
  SettingsScreen shows a "N users online / Running: …" row, hidden when null
  (hide, don't crash).

Deferred (web-only / no-op for mobile):
- **User status / presence** (`users.enable_status`) — the web paints a green
  presence dot on the sidebar avatar (Sidebar.svelte:1693, hardcoded online).
  Beacon has no avatar surface → no-op.
- **User webhooks** (`ui.enable_user_webhooks`) — gates the "notifications"
  BUILTIN TOOL (BuiltinTools.svelte:59), not a surface. Beacon's notifications
  inbox (B9) is gated by `enable_notifications` instead → distinct concern.
- **Easter eggs** (`enable_easter_eggs`) — filters the `dg-DG` language from the
  picker (General.svelte:45) + a five-click night animation on About
  (About.svelte:23). Beacon has no language picker / About page → no-op.
- **Offline mode** (`offline_mode`) — an admin-settings display flag; Beacon is
  already offline-first (Room) → no-op.

## Drive connectors: Google Drive + OneDrive pickers (2026-12-18, gap-analysis Phase 6 B19)

B19 adds the two cloud-drive file sources to the ⊕ "Add to chat" sheet. Both
are gated menu items on the web (InputMenu.svelte) and become source tiles on
mobile. The gates were already decode-and-held in `ProtocolDtos.Features`;
B19 adds the credential blocks + the picker surfaces.

| Item | Evidence | file:line |
| --- | --- | --- |
| Google Drive gate | `features.enable_google_drive_integration` shows the menu item | InputMenu.svelte:596 |
| OneDrive gate | `enable_onedrive_integration` AND (`enable_onedrive_personal` OR `enable_onedrive_business`) | InputMenu.svelte:91-94,640 |
| Google credentials | `/api/config` `google_drive: {client_id, api_key}` — the GSI client + key | main.py:2627-2630 |
| OneDrive credentials | `/api/config` `onedrive: {client_id_personal, client_id_business, sharepoint_url, sharepoint_tenant_id}` | main.py:2631-2636 |
| Google auth | GSI `initTokenClient` scope `drive.file` + `requestAccessToken()` (popup) | google-drive-picker.ts:75-92 |
| Google picker | `PickerBuilder` NAV_HIDDEN + MULTISELECT, DocsView LIST, no folders, the web's mime filter | google-drive-picker.ts:175-186 |
| Google download | google-apps → `export?mimeType=` (document/presentation→text/plain, spreadsheet→text/csv, else application/pdf); else `?alt=media` | google-drive-picker.ts:122-137 |
| OneDrive auth | MSAL `PublicClientApplication`, authority `consumers` (personal) or `sharepoint_tenant_id`/`common` (organizations), `redirectUri = window.location.origin` | onedrive-file-picker.ts:64-84 |
| OneDrive scopes | organizations → `{sharepointUrl}/.default`; personal → `OneDrive.ReadWrite` | onedrive-file-picker.ts:134-137 |
| OneDrive download | Graph `{endpoint}/drives/{driveId}/items/{id}` → `@content.downloadUrl` → fetch | onedrive-file-picker.ts:254-284 |

Beacon deltas:
- **Config** — `AppConfig.google_drive` / `AppConfig.onedrive` decoded
  (`GoogleDriveConfig` / `OneDriveConfig`); they ride the /api/config fetch into
  `UiState.googleDrive` / `UiState.oneDrive` (ChatViewModel flows).
- **Gates** — AddToChatSheet shows a "Google Drive" tile when
  `enable_google_drive_integration == true` and an "OneDrive" tile when
  `enable_onedrive_integration == true && (enable_onedrive_personal ||
  enable_onedrive_business)` (hide, don't crash).
- **Pickers** — `DrivePickerSheet` hosts the connector's picker HTML
  (`assets/drive/google-drive-picker.html`, `assets/drive/onedrive-picker.html`)
  in a WebView, mirroring the web pickers. The OAuth consent rides a popup
  (GIS/MSAL `window.open`); a popup WebView has no `window.opener`, so the
  consent's postMessage would be lost — the popup's WebViewClient intercepts the
  redirect URL (token in the fragment) AND re-injects an opener shim on every
  navigation, delivering the token back via `window.__onToken`. Selected files
  are fetched in the WebView and handed back base64-encoded; each is written
  into the FileProvider-covered cache dir and attached like the camera path.
- **OneDrive adaptation** — the web's hosted picker opens a popup and talks over
  a MessageChannel; two WebView instances don't share a JS context, so the
  channel can't survive. The mobile picker lists the drive via Graph
  (`/me/drive/root/children`) and renders a tappable file list (folder
  navigation + multi-select) instead. Personal/business sign-in buttons render
  per configured client (the web's tab, InputMenu.svelte:899).

## Video generation: generate_video + message files (2026-12-19, gap-analysis Phase 6 B14)

- **Wire flag** — the request's `features.video_generation` is a plain Boolean
  mirroring `image_generation` (Chat.svelte:5420-5426 getFeatures sends
  `true`/`{model}`/`false`; Beacon sends the Boolean, encodeDefaults=true so it
  always rides). Gate: `enable_video_generation` (main.py:2555
  `video_generation.enable`); the composer chip hides when the gate is off.
- **Emission** — the `generate_video` builtin persists the finished video to the
  message (`Chats.add_message_files_by_id_and_message_id`, builtin.py:483-487)
  and emits `{type:'chat:message:files', data:{files:[{type:'video', id, url,
  name, content_type}]}}` (builtin.py:494-501). `generate_image` emits the same
  shape with `type:'image'`. The `url` is the relative
  `/api/v1/files/{id}/content` path (needs the Bearer via get_verified_user,
  files.py:836) — the UI fetches it authenticated.
- **Render** — the message's `files` array renders inline (web parity
  ResponseMessage.svelte:810-824: `<Image src>` / `<video src controls>`).
  `PartBuilder.addFilePart` splits entries: video→GeneratedVideo, image→
  GeneratedImage, file→File (the display_file chip affordance). The UI fetches
  the authenticated url → cache → inline Media3/bitmap (PartsView
  GeneratedImagePane/GeneratedVideoPane); a tappable chip stands in while the
  fetch is pending / on failure.
- **Persistence** — the files array rides `meta["files"]` (Room) so repaints
  render the media parts (ChatReconciler/ChatRepository toEntity carry it;
  ChatEngine.renderOf parses it). The server owns persistence; the post-turn
  refreshServerChat adopts the message's files array.

## Voice call mode: realtime audio loop (2026-12-19, gap-analysis §C C1)

- **Gate** — `audio.realtime.enabled` (main.py:2599-2603, the `audio` config
  block) hides the composer's call chip when off/false/absent (hide, don't
  crash). `audio.realtime.model` / `.voice` are informational — the server pins
  them in the provider `session.update` (realtime.py:480-509).
- **Transport** — `WS /api/v1/audio/realtime` (main.py:793 mounts the audio
  router at `/api/v1/audio`; realtime.py:361 defines `/realtime`). The client
  sends `{type:'auth', token}` within 10 s (realtime.py:368-375); the server
  validates it, pins the provider session, and replies `bridge.ready`
  {model, voice, sample_rate:24000} (realtime.py:510). A wrong sample rate is
  fatal (the audio loop is 24 kHz end to end — realtime.ts:359).
- **Turn-based, not bidirectional** — the client streams mic PCM (24 kHz 16-bit
  mono, base64) as `input_audio_buffer.append` (realtime.py:134-137, ≤48000
  bytes/event). Server VAD fires `input_audio_buffer.speech_started` (barge-in:
  the client flushes the queued assistant audio) / `speech_stopped`, then
  `conversation.item.input_audio_transcription.completed` {item_id, transcript}
  (realtime.ts:374-385). The client adds the user message and sends
  `bridge.respond` {item_id} to trigger the reply (realtime.ts:409-414).
- **Assistant audio** — `response.output_audio.delta` {delta: base64 PCM} rides
  to a streaming AudioTrack (realtime.ts:431-454); its text rides
  `response.output_audio_transcript.delta`. Keepalive: `bridge.ping` →
  `bridge.pong` (realtime.py:518-519); a stale pong (>45 s, realtime.ts:192)
  fails the call.
- **Audio I/O** — `RealtimeAudio` (core/network/realtime): AudioRecord
  VOICE_COMMUNICATION @24 kHz (echo cancellation so the mic never feeds the
  speaker back) in 960-sample/40 ms quanta (the web worklet's quantum,
  realtime-audio.js:5); a playback thread drains a queue into the AudioTrack.
  Barge-in flushes the queue + the track.

## Tags: filter + manual tagging (2026-12-19, gap-analysis §C C3)

Tags are the chat owner's records in a `resource_tag` table (models/tags.py:34-64,
UniqueConstraint resource_type+resource_id+tag_id). `TagModel` = {id, name,
user_id, meta?} (tags.py:66-71); `id` = `get_tag_id(name)` = sanitize + lower +
spaces→underscores (tags.py:83-85). The write routes answer with the REFRESHED
tag list, so one `List<ChatTagRow>` decode serves all four routes.

| Route | Shape | Proof |
| --- | --- | --- |
| `GET /api/v1/chats/all/tags` | → `list[TagModel]` — every tag the user has used (filter chips + editor suggestions) | chats.py:1216-1217 |
| `GET /api/v1/chats/{id}/tags` | → `list[TagModel]` — this chat's tags (editor's initial state) | chats.py:2562-2573 |
| `POST /api/v1/chats/{id}/tags` `{name}` | → `list[TagModel]` refreshed; 400 when the name sanitizes to 'none' | chats.py:2597-2631 |
| `DELETE /api/v1/chats/{id}/tags` `{name}` | → `list[TagModel]` refreshed; DELETE carries a JSON body (OkHttp `.delete(body)`) | chats.py:2634-2650 |
| `POST /api/v1/chats/tags` `{name, skip?, limit?}` | → `list[ChatTitleIdResponse]` — server-side filter by tag (web uses it; Beacon filters Room rows client-side instead) | chats.py:1429-1443 |

- **Server-generated tags** ride the SSE `chat:tags` event {data: [names]}
  (middleware.py:4210-4216) → `store.setChatTags` → Room. **Manual tags** ride
  POST/DELETE /{id}/tags. Both land in `ChatEntity.tags` (names), so the filter
  and the editor read one source.
- **Tag filter** is client-side (offline-first): chips come from allTags; the
  active chip filters Room rows by `tags.contains(name)`. The web's server-side
  `POST /chats/tags` is the parity fallback, not the primary path.
- **Tag editor** (chat ⋯ menu → "Tags") loads GET /{id}/tags (server-
  authoritative), renders removable chips + an add input + suggestions (allTags
  minus current). Writes persist the refreshed names to Room.
- Wire fixture: `ChatsTagsTest` (allTags/chatTags decode, addTag POST body,
  deleteTag DELETE-with-body). Goldens: `chats_home_tag_filter_light`,
  `chats_home_tag_editor_light`.

## Prompts write: create / edit / delete (2026-12-19, gap-analysis §C C4)

The Workspace prompts section was read-only; C4 adds the write path.
`PromptForm` = {command, name, content, data?, meta?, tags?, …}
(models/prompts.py:84-95); `PromptModel` = {id?, command, user_id, name,
content, …} (prompts.py:44-58).

| Route | Shape | Proof |
| --- | --- | --- |
| `POST /api/v1/prompts/create` `{command, name, content}` | → `PromptModel \| None`; gated by `workspace.prompts` / `workspace.prompts_import` or admin (403 otherwise) | prompts.py:139-198 |
| `POST /api/v1/prompts/id/{id}/update` `{command, name, content}` | → `PromptModel \| None`; creator / access-grant / admin | prompts.py:241-303 |
| `DELETE /api/v1/prompts/id/{id}/delete` | → bare bool (bodyless DELETE) | prompts.py:527 |

- **Permission gate** — the write affordances (＋ New prompt, per-row ⋯
  edit/delete) show for `role === 'admin' || permissions.workspace.prompts`
  (Workspace.svelte:55,201 — same rule as the skills tab). The READ list stays
  visible regardless. `SessionWorkspacePermissions.prompts` decodes the flag.
- **Refused write = null, never a crash** — create/update answer
  `PromptModel | None`; a 403 decodes to null (runCatching) and the list simply
  doesn't change.
- **State-driven screen** — WorkspaceScreen now takes `LoaderState` +
  `WorkspaceActions` (like the other surfaces) so a golden can render it; the
  host (MainActivity) owns the SurfaceViewModel.
- Wire fixture: `PromptsWriteTest` (create POST body, update route, 403 → null,
  bodyless delete). Golden: `workspace_prompts_write_light`.

## Models presets write: create / edit / toggle / delete (2026-12-20, gap-analysis §C C4)

The Workspace gained a Models section (web parity: Workspace.svelte:161-176 —
the section shows for `role === 'admin' || permissions.workspace.models`).
`ModelForm` = {id, base_model_id?, name, meta, params, access_grants?,
is_active, commit_message?} (models/models.py:252-266); `ModelModel` adds
version_id/user_id/access_grants/is_active/updated_at/created_at
(models/models.py:208-227).

| Route | Shape | Proof |
| --- | --- | --- |
| `GET /api/v1/models/list?page=1` | → `{items, total}`; rows carry `is_active` + `write_access` (models.py:296-308) | models.py:238-317 |
| `POST /api/v1/models/create` `{id, base_model_id?, name, meta, params}` | → `ModelModel \| None`; gated by `workspace.models` / admin (401 otherwise); non-admins REQUIRE base_model_id (models.py:390-394) | models.py:355-449 |
| `POST /api/v1/models/model/update` — the id rides the BODY (models.py:1188-1193), NOT the path | → `ModelModel \| None` | models.py:1188-1268 |
| `POST /api/v1/models/model/toggle?id={id}` — the id rides a QUERY param (models.py:1141-1143, no annotation → query; the web encodes it, apis/models.ts:294-297 — ids may contain `/` and `&`) | → `ModelResponse \| None`; 200 = toggled | models.py:1139-1186 |
| `POST /api/v1/models/model/delete` `{id}` (ModelIdForm, models.py:787-788) — a POST with a body, NOT a DELETE | → bare bool | models.py:1344-1384 |

- **meta/params are REQUIRED** by ModelForm (models.py:262-263) but every
  ModelMeta/ModelParams field has a default — the minimal shapes
  `meta: {description}` + `params: {}` are valid.
- **Permission gate** — the Models section shows for
  `role === 'admin' || permissions.workspace.models` (Workspace.svelte:53,161);
  the per-row ⋯ menu additionally requires the row's `write_access`
  (models.py:296-308 — creator / access-grant / admin+BYPASS), same rule as
  Skills rows. `SessionWorkspacePermissions.models` decodes the flag.
- **Base-model picker** — the create editor's base-model dropdown lists the
  chat registry (`GET /api/models`) minus machine-owned rows (web parity:
  stores/index.ts:110-111 + machines.ts:39 — `owned_by === 'machine' ||
  'terminal'`). `OwuiModel.owned_by` decodes the kind.
- **Refused write = null, never a crash** — create/update answer
  `ModelModel | None`; a 401 decodes to null (runCatching) and the list simply
  doesn't change.
- Wire fixture: `ModelsWriteTest` (create body incl. meta/params, null
  base_model_id omitted, update route, toggle query encoding, delete body,
  401 → null, list envelope decode). Golden: `workspace_models_write_light`.

## Proxy capture: WebView cookie + JWT capture (2026-12-21, gap-analysis §C C5b)

The sign-in WebView (`OAuthProviderSheet`) owns the global `CookieManager`;
behind a reverse proxy the proxy sets its own cookies (Cloudflare clearance,
session affinity, …) that OkHttp never sees. ADR-0012 deferred "the full
WebView capture flow (grabbing cookies + JWT on the instance origin)" — C5b
lands it. The capture is automatic at OAuth sign-in; the headers editor's
pasted `Cookie` header remains the manual fallback.

| Piece | Shape | Proof |
| --- | --- | --- |
| JWT half | the `token` cookie (httponly=false) → `adoptCredentials(Password, token)` — unchanged | oauth.py:2430-2437 |
| Cookie half | `CookieManager.getCookie(instanceUrl)` → `ProxyCookieCapture.capture` drops the managed cookies, stores the rest in SecureStore (`proxy_cookies` alias), replayed as a `Cookie` header on same-origin requests | Interceptors.kt `attachInstanceAuth` |
| Managed cookies | `token` (rides `Authorization: Bearer`) + `mfa_challenge` (names the MFA step) — never replayed as proxy cookies | oauth.py:2419-2427, 2430-2437 |

- **Capture point** — `OAuthProviderSheet.reportIfCallback` fires
  `onProxyCookies(originCookies)` on every cookie-store poll iteration
  (idempotent; the ViewModel re-adopts). The proxy cookies are set by the
  proxy BEFORE the OAuth flow, so they're present on the first read.
- **Replay precedence** — captured cookies ride same-origin requests as a
  `Cookie` header; a manual `Cookie` custom header (headers editor) overrides
  them (`builder.header` replaces). Cross-origin requests never carry them
  (same-origin rule, Interceptors.kt).
- **Persistence** — SecureStore (Keystore AES/GCM) under `proxy_cookies`;
  cached hot in `SessionStore._proxyCookies`; wiped on sign-out (§11
  "credentials in Keystore only").
- **Password / API-key sign-in** — no WebView, so no capture; the headers
  editor's pasted `Cookie` header covers those users (the simple form).
- Wire fixture: `ProxyCookieCaptureTest` (managed-cookie drop, odd input,
  trim, encode round-trip, defensive decode) + `InterceptorRulesTest`
  (captured cookies ride same-origin, never cross-origin, manual override,
  blank attaches nothing).

## Webpage attachments (2026-12-27)

| Call / shape | Verified behavior | Proof (open-webui clone) |
| --- | --- | --- |
| `POST /api/v1/retrieval/process/url?process=true` | JSON body `{url, collection_name}` (`collection_name` may be null); response `{status,type,name,url,collection_name?,content?,file?}`. `web`/`youtube` return raw text in `content`; `image`/`file` return the uploaded file model in `file`. | `backend/open_webui/routers/retrieval.py:422-433,2094-2165`; `src/lib/apis/retrieval/index.ts:341-380` |
| Webpage input | Newline-separated absolute HTTP(S) URLs are trimmed, invalid lines discarded, and duplicates removed. | `src/lib/components/chat/MessageInput/AttachWebpageModal.svelte:20-35`; `src/lib/utils/index.ts:1049-1059` |
| Completion attachment conversion | Text items use `{type:'text',name,url,context:'full',file:{data:{content},meta:{name,source}}}`. Uploaded image/file items use the server id, `type`, `url:<id>`, `content_type`, `size`, `collection_name`, and the full uploaded `file` object. | `src/lib/components/chat/Chat.svelte:2588-2652` |

Beacon implements this in `FilesApi.processUrl`, `WebpageUrls`, and
`FileAttachment.fromProcessUrl`; the composer dialog feeds the existing pending
attachment chips and send pipeline. Fixtures: `FilesApiProcessUrlTest` and
`WebpageAttachmentTest`.

## Terminal shell sessions (2026-12-27, core API/client slice)

The Open Terminal upstream is external to the Open WebUI clone; these shapes are
verified against the web client and the Open WebUI proxy, not guessed from a
mobile UI. `MachinesApi` rides the existing machine prefix and catch-all proxy.

| Item | Verified behavior | Proof (open-webui clone) |
| --- | --- | --- |
| Create session | `POST {machineBase}/api/terminals` with **no body** → `{id}` | `src/lib/stores/chatViewStates.ts:286-292`; proxy methods/body forwarding `backend/open_webui/routers/machines.py:558-580,684-696` |
| Revalidate session | `GET {machineBase}/api/terminals/{encodeURIComponent(sessionId)}` before each socket attempt | `src/lib/components/chat/XTerminal.svelte:145-154`; `src/lib/components/chat/Tabs.svelte:825-831` |
| Delete session | `DELETE {machineBase}/api/terminals/{encodeURIComponent(sessionId)}` | `src/lib/components/chat/Tabs.svelte:562-567` |
| Shell socket | `WS {machineBase}/api/terminals/{encoded session id}`; the proxy quotes the opaque id as one upstream segment | `backend/open_webui/routers/machines.py:878-880,920-927` |
| First-message auth | On open send `{resume:true, cursor, flow_control:true, process_info:true, type:'auth', instance_user_id?, model_id?, token, chat_id}`; token is the current JWT, never a URL token | `src/lib/apis/machines/socket.ts:38-60`; `backend/open_webui/routers/machines.py:784-816,942-948`; `XTerminal.svelte:151-169` |
| Input controls | Binary input bytes; JSON `{type:'resize',cols,rows}`, `{type:'ack',cursor}`, `{type:'ping'}`; chat bind `{type:'chat',chat_id}` | `XTerminal.svelte:163-166,218-224,317-332`; `src/lib/apis/machines/socket.ts:3-35` |
| Server controls/output | `process {name}`, `flow_control`, `output {end,truncated}`, `chat {chat_id?,error?}`; binary output carries the pending `end`; non-control text is rendered as output | `XTerminal.svelte:173-237`; chat confirmation `src/lib/apis/machines/socket.ts:12-35` |
| Resume/flow control | After binary output, advance cursor to `end`; when flow control was requested, send `{type:'ack',cursor}`; `output.truncated` emits the earlier-output notice | `XTerminal.svelte:191-235` |
| Close/reconnect | Stop on 1000, 4001, 4003, 4004; other closes/transport failures retry with 1 s doubling to 10 s; revalidate and resume on each attempt | `XTerminal.svelte:238-260`; proxy close forwarding `backend/open_webui/routers/machines.py:961-1026` |

Beacon implementation: `core/api/MachinesApi.kt` (session create/revalidate/
delete), `core/network/machine/TerminalShellProtocol.kt` (pure codec and
control builders), and `core/network/machine/TerminalShellClient.kt` (socket,
cursor/ack, chat binding, ping and reconnect loop). `MachineSocket` queues the
first-message auth before publishing `Opened` (so consumer resize/ping frames
follow it) and normalizes ws(s) origins for the existing same-origin credential
lookup. Fixtures: `MachinesApiTerminalTest`,
`TerminalShellProtocolTest`, and `MachineSocketTest`.

## Live socket confirmations and elicitation (2026-12-27)

| Item | Verified behavior | Proof (open-webui clone) |
| --- | --- | --- |
| Interactive envelope | `sio.call('events', {chat_id,message_id,data:{type,data}})` keeps the Socket.IO ack. Interactive types are `confirmation`, `input`, `request:user_input`, and `request:elicitation`; the server adds `interaction_id` and emits `request:interaction:done` after resolution | `backend/open_webui/socket/main.py:1814-1833,1843-1862,1895-1905` |
| Tool confirmation | `{type:'confirmation',data:{tool_call:{id,name,arguments}}}` is approved only by ack `true`; any other value rejects the call | `backend/open_webui/utils/middleware.py:3262-3273`; web dispatch `src/lib/components/chat/Chat.svelte:1894-1923` |
| Generic confirmation/input | `confirmation` uses title/message and Boolean ack; `input` uses title/message/placeholder/value/input type/options and returns the entered value (or `false` on cancel) | `src/lib/components/chat/Chat.svelte:2141-2175,6281-6302` |
| MCP elicitation | `{type:'request:elicitation',data:{mode,message,requestedSchema,server_name,url?}}`; accepted form responses are `{action:'accept',content}` and the other actions are `decline`/`cancel` | `backend/open_webui/utils/mcp/client.py:93-123`; `src/lib/components/chat/ElicitationDialog.svelte:30-45,62-169` |
| Ask-user response | `{answers:{questionId:label}}`; cancellation is `{status:'cancelled',answers:{}}`. A live ack must not be followed by a second HTTP resolve | `backend/open_webui/tools/builtin.py:716-740`; `backend/open_webui/socket/main.py:1861-1862` |

Beacon keeps these calls in a queue and resolves the original ack in `ChatEngine` /
`SocketEnvelope.replyJson`; `HostInteractionDialog.kt` provides the native dialogs.
Fixtures: `HostInteractionTest` and `ChatEngineInteractionTest`.

## Structured MCP app embeds (2026-12-27)

| Item | Verified behavior | Proof (open-webui clone) |
| --- | --- | --- |
| Embed object | `{type:'mcp_app',server_id,tool_name,binding,arguments,result}`; `arguments` and raw `result` must remain JSON trees | `backend/open_webui/utils/mcp/client.py:236-252`; `src/lib/components/chat/Messages/MCPApp.svelte:4-11` |
| Render dispatch | Object embeds with `type === 'mcp_app'` use `MCPApp.svelte`; string embeds retain the iframe path | `src/lib/components/chat/Messages/ResponseMessage.svelte:836-855`; `src/lib/components/common/ToolCallDisplay.svelte:245-268` |
| Embed clearing | `chat:message:embeds` / `embeds` assigns `message.embeds = data.embeds` even for `[]`; an explicit empty array clears prior cards. Saved message embeds are also retained on Room reload. | `src/lib/components/chat/Chat.svelte:2042-2043`; `src/lib/components/chat/Messages/ResponseMessage.svelte:755-772` |
| RPC | `POST /api/v1/tools/id/{encodeURIComponent('server:mcp:'+server_id)}/mcp/app/rpc` with exactly `{tool_name,binding,method,params}`; methods are `tools/call`, `resources/read`, `resources/list`, `ui/resource` | `backend/open_webui/routers/tools.py:292-359`; `src/lib/components/chat/Messages/MCPApp.svelte:42-67` |
| UI resource | `ui/resource` returns `{html,ui,tool,csp,additional_csp}`; the web injects both CSP directives into the app document | `backend/open_webui/routers/tools.py:342-350`; `src/lib/components/chat/Messages/MCPApp.svelte:112-224` |
| AppBridge transport | JSON-RPC 2.0 over `postMessage`; `ui/initialize` negotiates `protocolVersion` and returns `hostInfo`, `hostCapabilities`, and `hostContext`; `ui/notifications/initialized` is followed by `tool-input` and `tool-result`; size/theme changes use `host-context-changed`; teardown uses `ui/resource-teardown` | `src/lib/components/chat/Messages/MCPApp.svelte:17-18,112-224`; `package.json:73` pins `@modelcontextprotocol/ext-apps` 2.0.4 |
| App callbacks | `tools/call` requires a Tool call confirmation before RPC; `resources/read`/`resources/list` forward to the same RPC route; `ui/message` requires Confirm Prompt from Embed; `ui/open-link` allows only HTTP(S) without credentials; `ui/download-file` requires Download confirmation and saves embedded or fetched resources | `src/lib/components/chat/Messages/MCPApp.svelte:69-110,139-190`; RPC allow-list/validation at `backend/open_webui/routers/tools.py:292-359` |

Beacon decodes these objects into `ChatPart.McpApp`, preserves them through the
stream and Room repaint paths, and provides `McpAppApi`, a sandboxed document,
and the native AppBridge. The bridge implements initialization, tool/resource
RPC, prompt/link/download confirmations, host context, size reporting, and
graceful teardown. Unsupported RPC methods return JSON-RPC errors because the
server route does not expose them. Fixtures: `McpAppEmbedsTest`,
`McpAppStreamParserTest`, `McpAppApiTest`, and `McpAppBridgeTest`.
