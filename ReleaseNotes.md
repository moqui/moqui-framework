# Moqui Framework Release Notes

## Release 4.1.0 - Not Yet Released

### New Features

- TransactionCacheDb, a multi-tx alternative to TransactionCache that uses an H2 in-memory database overlay
- LlmClient / LlmFacade OpenAI-compatible LLM client (see details below)
- Assist Screen: AI assistant with chat on the left and screen canvas on the right; AI generates forms, user clicks submit; if no skill exists for requested action, AI figures it out in a sim and writes a skill, then validates the skill on first use (TransactionCacheDb is part of the sim isolation)
- Assist Adjust: on a canvas, describe what to change or what is wrong. That note, the current screen, and any render errors are sent back so the model revises the write_ui output.

#### LlmClient and LlmFacade

The framework now includes an OpenAI-compatible LLM client, similar in shape to ElasticFacade: named profiles
intern the HTTP pool and protocol, and `ec.llm.getDefault()`, `ec.llm.getClient(name)`, and the Groovy alias
`ec.llm.client(name)` each return a new fluent `LlmClient` builder. The builder is not thread-safe; do not intern
it or store it in a singleton or service field.

```
def result = ec.llm.getDefault()
        .system("You are a helpful assistant.")
        .user("Summarize this order")
        .call()
```

- OpenAI-compatible protocol (`/v1/chat/completions`) for OpenAI, Azure OpenAI, Ollama, and other compatible
  servers. Sync `call()` and streaming `stream(LlmStreamListener)` via RestClient.streamSse.
  An opt-in Responses protocol (`org.moqui.impl.llm.OpenAiResponsesProtocol`, `/v1/responses`) serves OpenAI
  and xAI with `store` forced off; reasoning items are replayed from the conversation. Chat Completions replays
  `reasoning_content` and tool-call fields such as a Gemini thought signature so a later tool turn is accepted.
- Conversations persist as `LlmConversation` / `LlmMessage` / `LlmCallLog`. History is durable; the prompt window
  is a view of it. `injectContext` is untrusted CONTEXT, never SYSTEM.
- Artifact type `AT_LLM` (authz and tarpit enabled). Seed grants ADMIN `AUTHZT_ALWAYS` on group `LlmProfiles`
  with `inheritAuthz=N` so that does not skip later service/screen/entity checks. Servlet access is permission
  `LlmGateway` (ADMIN by default).
- Agent loop: server tool `request` (method + path through ScreenRender on the same thread, authz and tarpit ON;
  login-switch fields are stripped from the tool body) and client tool `write_ui` (schemaVersion 4 OpenUI Lang;
  `kind=vue-sfc` only when the profile sets `allow-vue-sfc`, default false). `run_service` calls only services with
  `authenticate="true"`. A sim-proposed skill cannot replace a shipped or active human/world skill, and it is promoted
  only after it is selected and a later server-side write succeeds. On the world rim, `run_service` and mutating
  `request` follow the active skill's `risk`: no skill refuses them, `reversible` runs, and `confirm` or
  `irreversible` waits for a click. Sim does not. Overlay SQL uses H2 column names (`VALUE` is `THE_VALUE`).
  Chart.js, mermaid, SimpleMDE, marked, DOMPurify, highlight.js, and CKEditor 4 standard-all load from `/libs`.
  A2A `Part.url` is only an existing readable `dbresource://` or `content://`. `SendStreamingMessage` pings during
  the provider wait. Sim refuses raw JDBC, service jobs, outbound HTTP
  that does not go through RestClient, file and content writes, and print. A2A is on only when `a2a_enabled` is `true`.
- Managed servlet at `/llm/*`. Not a provider-key proxy (keys stay on the profile). Service REST wrappers at
  `/rest/s1/moqui/llm/...` for sync JSON only; do not SSE through Service REST.

Servlet endpoints:

- `POST /llm/v1/chat` — SSE if `Accept: text/event-stream` or `body.stream`; otherwise JSON (202 if yielded)
- `POST /llm/v1/chat/{id}/resume`
- `POST /llm/v1/chat/{id}/cancel` (alias `POST /llm/v1/conversations/{id}/cancel`)
- `GET /llm/v1/conversations` — list (owner; ADMIN may see all). Query `profile`, `purpose`
- `GET /llm/v1/conversations/{id}` — owner and ADMIN only
- `GET /llm/v1/profiles` — names, model, allow-* flags; no API keys

#### A2A 1.0 Server

Opt-in remote-agent surface in front of the existing LLM stack. Off by default (`a2a_enabled=false`); both endpoints answer 404 until an operator turns it on.

- JSON-RPC 1.0 at `POST /llm/a2a/jsonrpc` (SSE on the same URL for `SendStreamingMessage` / `SubscribeToTask`). Auth is the existing `LlmAuthFilter` / permission `LlmGateway`. Strict `A2A-Version: 1.0`.
- Public Agent Card at `GET /.well-known/agent-card.json`. Set `a2a_public_url` for the advertised URL, or `a2a_trust_forwarded_headers=true` to derive it from `X-Forwarded-Proto`/`X-Forwarded-Host` (any client can forge those headers).
- Inbound Part caps: `a2a_max_part_bytes` (default 65536) and `a2a_max_parts` (default 32), rejected as JSON-RPC `-32602`.

#### LLM Operator Notes

Environment variables / Java properties (also `default-property` in Moqui Conf XML; underscores or dots):

- `llm_openai_url` — default `https://api.openai.com`. An origin (no path, or `/` only) gets
  `/v1/chat/completions` appended. A full URL (path other than `/`, or any `?query`) is used as the endpoint
  and the default path is not appended.
- `llm_openai_api_key` — secret. Blank omits the auth header (Ollama and other local servers). `getClient()`
  does not throw for an empty key; hosted OpenAI/Azure then fail on HTTP 401.
- `llm_openai_model` — default empty. Set this or `LlmClient.model()`; `call()` throws if neither is set
  (no dated default model is shipped).
- `llm_log_content` — default false. If true, `LlmCallLog` stores request and response JSON (PII). Keep false
  in production unless you have a retention and access plan.

URL examples:

- OpenAI origin: `url="https://api.openai.com"` becomes `https://api.openai.com/v1/chat/completions`
- Ollama with no API key: `url="http://127.0.0.1:11434"` and blank `api-key` (auth header omitted)
- Azure origin + path + query, raw `api-key` header (no Bearer):

```
<profile name="azure" url="https://myres.openai.azure.com"
        path="/openai/deployments/gpt4o/chat/completions"
        api-key="${AZURE_OPENAI_KEY}" auth-header-name="api-key" auth-header-pattern="${api-key}"
        model="gpt-4o">
    <query name="api-version" value="2024-10-21"/>
</profile>
```

  Equivalent full URL (default path is not appended):
  `url="https://myres.openai.azure.com/openai/deployments/gpt4o/chat/completions?api-version=2024-10-21"`

Other production notes:

- Tarpit seed: 30 `AT_LLM` hits per profile name per 60 seconds, then 5 minutes blocked (`ALL_USERS` ×
  `LlmProfiles` in `LlmTypeData.xml`). Tighten or loosen in the DB.
- `allow-tx-over-http` defaults false. `call()` / `stream()` throw if a JTA transaction is in place (default
  TX timeout 60s vs LLM timeout 120s). Service jobs hold a TX for the job service — commit (or suspend)
  before the LLM call; do not set `allow-tx-over-http=true` to paper over a job TX. Service REST wrappers
  already suspend the `/rest/s1` screen TX around the call.
- Servlet `allowed-path` is fail-closed on the **default** profile: with no prefixes the servlet does not
  attach the `request` tool. Internal `LlmTool.request()` with no prefixes still means any path the user
  is authorized to hit. Profile `allow-unprefixed-request="true"` (Assist) attaches that unprefixed tool;
  operators may still add `allowed-path` prefixes to **narrow** it.
- `text-fts` field type: `LIKE` / `NOT LIKE` uses the database `fts-style` (H2 native full text, Postgres `tsvector`, MySQL `FULLTEXT`; other databases keep SQL `LIKE`). `LlmSkill` description and body use it for `find_skill`. See `framework/plans/DbFullTextSearch.md`.
- Assist tool results include message-facade errors, warnings, and field errors on success and failure. Large results are shortened by whole rows and keys. QuickSearch and QuickLookup `actions` responses keep the search and lookup maps. The confirm panel shows the call parameters (password-like values hidden). Each turn the prompt gets this user's party, locale, time zone, and active organization, plus QuickSearch/QuickLookup `actions` paths for screens that user can view (omitted when none are mounted). `pin` remembers ids already returned by a screen. A failed write on the active skill records `LlmSkillUse` and an `LlmLesson`, which is injected with that skill. A 200 that still carries errors does not promote a skill.
- Assist **Force Skill Use** toggle (off by default): when on, the agent loop refuses
  `browse` / `request` / `run_service` / `write_ui` until the model calls `find_skill` with
  `select` (exact skill name) or `enter_sim`. Refusals are tool results with instructions; the
  server does not auto-enter sim. `enter_sim` does not auto-select the proposed skill; its result
  includes `proposedSkillId` and a hint that the skill is **not** active until `find_skill` `select`.
- Assist Universal Screen (`/qapps/assist`, tools component): chat + generated canvas. Profile
  `assist` uses a server-owned SYSTEM FTL (`system-location` under `component://tools/prompt/`,
  rendered with ResourceFacade `template()`), ignores client `system`, and enables
  `write_ui`, `browse`, `run_service`, and unprefixed `request`. `browse` lists screens/REST/services/entities
  the current user can VIEW (depth 1 default). Screen listings include parameters and forms; form-list
  children with data prep include `jsonPath` (`GET /apps/{screen}/actions/{formName}`, not `/qapps`) for find/list rows.
  Transition children include `method`, parameters, form fields, and `serviceName` when the transition is a
  single `service-call`. `match` searches those as well as name/title. Search screens exhaustively, then
  `/rest/s1`, then `run_service`, then `/rest/e1` last. Entity rows include `createService`
  (`create#EntityName`). Find forms: `write_ui` then GET `jsonPath` and `writeThrough` columns/rows (reads,
  no `enter_sim`). `write_ui` schemaVersion 4 is
  `kind=openui` (OpenUI Lang in `lang`, Vue 2.7 renderer + Quasar/m-* library on Assist.qvue;
  Script-mode `Mutation("request")` POSTs on generated Button click; Query GET fills tables;
  `Link` opens `/qapps` screens in a new tab with path/params/hash; charts via Chart.js
  (`BarChart`/`LineChart`/`AreaChart`/`PieChart`); markdown/mermaid via `MarkDownRenderer`/`Mermaid`;
  `writeThrough` merges statements by name) or `kind=vue-sfc` (escape-hatch Vue 2 SFC parsed with
  `httpVueLoader.parse`). Legacy `kind=form` xml-form widgets still enrich. SSE `write_ui_delta`
  streams partial `lang` onto the canvas. Script mode runs canvas Mutations (and leftover
  `actions[]`) in the browser; Agent mode resumes and the model calls tools. `kind=screen-xml`
  is still not implemented.
- `write_ui` on the servlet requires profile `allow-write-ui="true"`. Client `tools` may only subset
  `{request, write_ui, browse, run_service}`. POST `/llm/v1/chat` may pass `extraBody` (merged into the
  provider JSON) for vendor knobs such as Qwen `chat_template_kwargs` / `tool_choice`.
- Purge old rows with `org.moqui.impl.LlmServices.clean#LlmData`. `daysToKeep` (default 90) deletes conversations,
  messages and call logs; `contentDaysToKeep` (default 14, 0 skips it) clears only the stored prompt and response text
  of older call logs and keeps the row. The `clean_LlmData_daily` ServiceJob is in the seed-initial data, active, 2 AM
  nightly.
- System app: System > LLM has conversations (with messages, provider calls, skill use and state), calls, daily usage,
  skills (review queue, edit, approve, supersede, lessons), a retrieval test, and a read-only view of each profile
  with a connection test. All of it is ADMIN access like the rest of the System app. Conversation detail and call
  detail show full prompts and responses when the profile has `log-content="true"`.
- Skills a sim proposes stay Proposed until a person approves them in System > LLM > Skills. Only human-approved skills
  can set `risk: reversible` to skip the confirmation click. Set the `llm_skill_auto_admit` property or environment
  variable to `true` to promote a sim skill automatically after one successful write (single-tenant setups only).
- Generated Vue screens (`write_ui` kind `vue-sfc`, `allow-vue-sfc`, off by default) run in a sandboxed frame with an opaque
  origin and a CSP with no network, so they cannot use the session, cookies, storage or the CSRF token, and the only way out
  is a validated message channel. Generated code reads data with `this.$bridge.get(path, query)`, which goes to the read-only
  `GET /llm/v1/read` endpoint. That endpoint runs the profile's `request` tool as the user and refuses a path that would
  change data. Code that uses `fetch`, `$.ajax`, `this.$root`, the CSRF token or an `m-*` widget other than `m-text-line`,
  `m-drop-down`, `m-date-time`, `m-display`, `m-date-period` and `m-container-box` reports an error. Writes happen only
  through the canvas actions the page runs from a click. See
  `runtime/base-component/webroot/screen/webroot/js/assist/README_SANDBOX.txt`.
- Turn lease: `LlmConversation.turnOwner` and `turnLeaseThru` make single-flight hold across several Moqui nodes. The
  node running a turn renews its lease every 20 seconds (90 second lease). Another node takes a Streaming conversation
  over only after the lease runs out. Cancel is also noticed across nodes, by polling the stored status. Node clocks
  should agree to within a few seconds, which clustered deployments already need.
- Sim (`TransactionCacheDb`): if a transaction that wrote to the sim rolls back, the sim is terminated with
  `SimTerminatedException` and the agent is told to start a new one. A failure before any write (a validation error) does
  not end the sim. `EntityFacade.getConnection(...)` is refused in a sim session, because a JDBC connection bypasses the
  overlay. Aggregate view entities are answered from production until the sim changes one of their member entities, then
  from a full copy of the members.
- Browser clients: `fetch` POST + `ReadableStream`, not `EventSource` (`EventSource` is GET-only and cannot
  send JSON, CSRF, or Authorization). CSRF on servlet POST (`X-CSRF-Token` / `moquiSessionToken`) unless
  `moqui.request.authenticated` (successful Basic / `login_key`).
- `/cancel` while Streaming or Yielded returns 200 and aborts the in-flight RestStream; other statuses 409.
  `POST /chat` or `/resume` while Streaming is 409 (Yielded must resume). SSE pings every
  `sse-ping-seconds` (default 15).
- Credential-looking query parameters (key, token, secret, sig, auth, password) and header names (including `Authorization`, `api-key` and `x-api-key`) are masked in RestClient
  logs and exception messages, and logged error bodies are capped at 2000 characters.
- **RestClient behavior change:** a response's `headers()` is still a map from header name to a list of values, but each
  list element is now one received header line exactly as sent (Jetty `HttpField.getValue()`), where it used to be
  that line cut apart on commas (`getValues()`). A header whose value contains commas, such as `Set-Cookie` with an
  `Expires` date or a `Date`, was previously split into pieces that no longer meant anything. Code that reads a
  header sent as one comma-separated line and expects separate elements must now split it itself.
- The web libraries fetched by `runtime/base-component/webroot/build.gradle` are now downloaded over https and checked
  against SHA-256 values in `libChecksums`. A mismatch fails the build. Update the matching entry when you change a
  library version.

## Release 4.0.1 - Not Yet Released

Moqui Framework 4.0.1 is a patch follow-up to 4.0.0. It includes a more
thorough AI-assisted security review with SECURITY_SURFACE.md documentation
and two new test suites (Spock and external Python; see SECURITY_TESTS.md).

Please update to this release or backport changes. If backporting, contact a
Board Member for more information to ensure full coverage.

To help with review of deployments, the SECURITY_SURFACE.md doc consolidates
and clarifies security details that have been more scattered and less formal.

### New Features

- Library updates in `framework/build.gradle` (that file is the full list). Notable:
  - Groovy 5.0.3 to 5.1.1
    (the compiler needs more memory, so the main `build.gradle` sets the max heap of its worker process to 2g for the framework
    and all components; this fixes `compileGroovy` failing with "Java heap space")
  - Apache Shiro 2.0.6 to 2.2.1 (still 2.x, not 3). Fixes session
    fixation (CVE-2026-43827) and missing Secure cookie flag (CVE-2026-43828).
    Moqui already rotates the HTTP session in `loginUser` (`makeNewSession`);
    Shiro 2.2's extra `changeSessionId()` on login is skipped so the
    authenticated Subject stays on the session the client cookie names.
  - jackson-databind 2.20.1 to 2.22.2, including CVE-2026-54514,
    CVE-2026-54515, CVE-2026-77310, CVE-2026-19032, and CVE-2026-83557
  - Jetty 12.1.5 to 12.1.12 (EE11 artifacts in lockstep), including gzip
    inflater leak (CVE-2026-1605), HTTP/1.1 request smuggling (CVE-2026-2332),
    and Digest auth encoding (CVE-2026-10050)
  - jsoup 1.21.2 to 1.23.2, including custom-Safelist XSS (CVE-2026-71497)
    and XML parser resource exhaustion (CVE-2026-75140)
  - Log4j 2.25.2 to 2.26.1, Freemarker 2.3.35, SnakeYAML 2.7, Commons
    Codec/IO/Logging/Validator/Collections4, commons-fileupload2 M5, and
    JUnit 6.1.3

### Upgrade notes: behavior and permissions in the last changes before this release

Framework and Tools:

- REST: a call to `/rest/s1` is committed before the response is sent, so a read right after a write
  sees the new data. A list of calls is all or nothing: an error in one undoes the others. A service with
  `transaction="ignore"` called this way has no transaction around it.
- Without a login a REST path takes one call, not a JSON list of them, and JSON-RPC takes no batch.
- For `/rest/` and `/rpc/` numbers in text are read the same for all locales: `1.234` is always
  1.234. Extremely large numbers (an exponent over 1000) are refused.
- `/actions` is not available for screens that need no login.
- After a form error passwords, card numbers and security codes are not kept and are to be entered again.
  In the log sensitive request parameters are `***`, long values are cut.
- Attempts to log in to the same account run one at a time, on each server. SMTP login (SubEtha,
  disabled by default) uses the same checks as other logins, and counts failed ones.
- The `/groovysh` WebSocket is only for pages of the same host, also if another is in
  `webapp.@allow-origins`. A `/notws` WebSocket without a login is closed.
- `/status` is empty for a request through a proxy until `webapp_client_ip_header` is set. New property
  `webapp_trusted_proxies` (`webapp.@trusted-proxies`): the addresses of your proxies. With it the client IP
  header is only used from those, and the client is the last address in it that is not one of them.
- `put#EntitySyncData` and `get#EntitySyncData` are for records only: a service in the data is an error, and
  login fields of `UserAccount` are left out. Set `entity_sync_user_accounts` to true to sync user accounts.
- Login as another user is refused for an account in a `user_privileged_groups` group by a user not in it.
- Mails with a reset password or an authentication code are not saved as `EmailMessage`.
- Wiki and `dbresource://` lookups see changes at once, with a few more queries. Saving a wiki page without its
  type does not move it. `wasm` and `mjs` files have their MIME type.
- `html_title`, `html_keywords` and `html_description` are text, encoded when rendered, and only come from
  actions. An add-on with its own root screen should do the same.

- Values in the form macros (find options, drop-downs, hidden and date fields, parameter names) are encoded as text when rendered. Option
  labels with HTML markup or entities are shown as they are written. An application with its own form macros should do the same.
- `WebUtilities.encodeHtmlJsSafe()` also escapes a backslash, so text with one reads back the same in a form. It is for text, not for
  JavaScript code.
- Labels from a transition (drop-down options, dynamic display, autocomplete, trees) are text in the browser, in all render
  modes. HTML markup or entities in a `label` are shown as they are written.
- `editable.@encode` is now `true` by default: the text, and the response of its transition, are shown as text. Set it to `false` only
  for text that is HTML from a trusted source.
- The default `securityLevel` of `m-mermaid` is `strict`. For click events or HTML in a diagram set it with the `config` attribute.
- The names `ec`, `sri`, `context`, `Static` and `null` are not set in the context from request parameters.
- The location of `render-mode.text` needs a scheme, like `component://` or `dbresource://`. A plain file path or `file:` is not rendered.
- When a screen or template has an error the page has no details (`[Template Error]`), see the log for them.
- In `saveFilename` characters that are not valid in a file name are replaced with an underscore.

User groups:

- A user adds others to groups the user is in. With the `ADMIN_PASSWORD` permission also to other groups, except those
  in `user_privileged_groups`. New property `user_application_admin_groups` (default `MarbleErpAdmin,
  POP_COMMERCE_ADMIN,HIVE_MIND_ADMIN`): a member adds users to groups of the same type, and their login fields are changed by a
  member or a user with `ADMIN_PASSWORD`. Add administrator groups of your own applications.

Mantle, SimpleScreens and applications:

- New permissions `CONTACT_TRUST_UPDATE` (trust level of an address), `ASSET_COST_UPDATE` (update of asset cost and owner,
  also in bulk) and `PROJECT_COST_VIEW` (costs and profit of projects). Without them the change is refused, and the costs are
  not shown. They are in the `seed-initial` data, which is not loaded in an upgrade. For an existing database load these
  records, without those for groups you don't have:

  ```xml
  <entity-facade-xml type="seed-initial">
      <moqui.security.UserPermission userPermissionId="CONTACT_TRUST_UPDATE" description="Change Trust Level of Contact Information"/>
      <moqui.security.UserGroupPermission userGroupId="ADMIN" userPermissionId="CONTACT_TRUST_UPDATE" fromDate="0"/>
      <moqui.security.UserGroupPermission userGroupId="MarbleErpAdmin" userPermissionId="CONTACT_TRUST_UPDATE" fromDate="0"/>
      <moqui.security.UserGroupPermission userGroupId="POP_COMMERCE_ADMIN" userPermissionId="CONTACT_TRUST_UPDATE" fromDate="0"/>
      <moqui.security.UserGroupPermission userGroupId="PopcAdminPurchasing" userPermissionId="CONTACT_TRUST_UPDATE" fromDate="0"/>
      <moqui.security.UserGroupPermission userGroupId="PopcAdminPurchasingSup" userPermissionId="CONTACT_TRUST_UPDATE" fromDate="0"/>
      <moqui.security.UserGroupPermission userGroupId="PopcAdminSales" userPermissionId="CONTACT_TRUST_UPDATE" fromDate="0"/>
      <moqui.security.UserGroupPermission userGroupId="PopcAdminSalesSup" userPermissionId="CONTACT_TRUST_UPDATE" fromDate="0"/>
      <moqui.security.UserPermission userPermissionId="ASSET_COST_UPDATE" description="Update Cost of Received Assets (posts accounting transactions again)"/>
      <moqui.security.UserGroupPermission userGroupId="ADMIN" userPermissionId="ASSET_COST_UPDATE" fromDate="0"/>
      <moqui.security.UserGroupPermission userGroupId="MarbleErpAdmin" userPermissionId="ASSET_COST_UPDATE" fromDate="0"/>
      <moqui.security.UserGroupPermission userGroupId="POP_COMMERCE_ADMIN" userPermissionId="ASSET_COST_UPDATE" fromDate="0"/>
      <moqui.security.UserGroupPermission userGroupId="PopcAdminAccounting" userPermissionId="ASSET_COST_UPDATE" fromDate="0"/>
      <moqui.security.UserPermission userPermissionId="PROJECT_COST_VIEW" description="View Costs and Profit of Projects"/>
      <moqui.security.UserGroupPermission userGroupId="ADMIN" userPermissionId="PROJECT_COST_VIEW" fromDate="0"/>
      <moqui.security.UserGroupPermission userGroupId="MarbleErpAdmin" userPermissionId="PROJECT_COST_VIEW" fromDate="0"/>
      <moqui.security.UserGroupPermission userGroupId="POP_COMMERCE_ADMIN" userPermissionId="PROJECT_COST_VIEW" fromDate="0"/>
      <moqui.security.UserGroupPermission userGroupId="HIVE_MIND_ADMIN" userPermissionId="PROJECT_COST_VIEW" fromDate="0"/>
  </entity-facade-xml>
  ```
- Changing the account of another user needs `ADMIN_PASSWORD` or `PARTY_PRIVATE_ADMIN`, whatever the value of
  `mantle_party_private_check`. Finding rates needs `TIME_ENTRY_RATE`, also to set rate fields of a time entry.
- Status, return and invoice fields are ignored in a direct call of `update#OrderPart`, `create#ShipmentItem` and
  `update#ShipmentItem`; use the services for a status change, invoice or return.
- A payment that goes from Delivered to Declined is no longer applied to invoices and its posting is reversed, for cards too.
  A payment is posted only when Delivered or Confirmed.
- Bank files: nothing is sent for an ended or moved account, and a notice of change does not change the status of the payment.
- Returns: no more is received than authorized, with a message for the rest. When part of an item is received by itself, with
  `receive#ReturnItem`, there is a new item for the rest. A delivered return shipment still completes the return.
- Cancel or reject of an order leaves parts as they are that are completed, cancelled or rejected.
- A shipment is not cancelled with its receipts when they are on an invoice or the return has its response.
- `issue#Asset` and `move#AssetReservation` need an asset of the same product. Accounting settings are only for internal
  organizations. A cloned product has its own content files.
- New property `mantle_record_access_check`, for users with the user or active organization entity filters: records named in
  a service called directly from a screen or REST that the filters hide from the user.
  - `log` (default in 4.0.x): the service runs, and there is a line in the log with the user, service and records
  - `refuse`: the service is refused. Before using it look in the log for `Record not in the organizations of the user`.

### XML Screen transition authorization

- Added `transition.@authz-action` (`view`, `create`, `update`, `delete`, `all`).
  Transitions are authorized for that action when they run and when links check
  whether they are permitted. They are no longer always treated as VIEW.
  - Default if omitted: a transition-level `service-call` uses that service's
    authz-action (or verb); `read-only` transitions default to view; other
    transitions with actions default to update; redirect-only transitions default
    to view. `read-only` is still about insecure URL parameters, not authz.
- Reviewed Tools/System transitions so privileged ones set `authz-action`
  explicitly (`update` or `all`): Service Run, cache clear, entity data export,
  ElFinder commands, instance start/stop, and similar. A VIEW-only inheritable
  ArtifactAuthz no longer runs those operations.
- Groovy Shell WebSocket now also requires AUTHZA_ALL on the Tools app (in
  addition to the `GROOVY_SHELL_WEB` permission).

### WebSocket handshake credentials

- `UserFacadeImpl.initFromHandshakeRequest` no longer logs anyone in from the
  upgrade **query string** (`api_key`, `login_key`, `authUsername` /
  `authPassword`). That matched neither HTTP request init (body/header only, not
  the query string) nor `SECURITY_SURFACE.md`.
- The handshake still uses the existing HTTP session, then HTTP Basic and
  `api_key` / `login_key` **headers**. Callers that put a key on
  `/groovysh?api_key=` (or `/notws`) must send a header or rely on the session
  cookie from a prior login.

### Security proof tests

- Added a catalog in `SECURITY_TESTS.md` mapped to OWASP Top 10:2025 and
  `SECURITY_SURFACE.md`.
- In-process Spock proofs under `framework/src/test/groovy/Security*.groovy`
  (run with `./gradlew :framework:test`).
- HTTP proofs against a running server in `framework/test/` (pytest + requests,
  not Gradle). Start Moqui, then `pytest`.

### Other web and REST hardening

- Entity Data Snapshot download takes a single path segment and requires update
  authz (same as delete). Parent-segment names are not found.
- `/fop` sanitizes `Content-Disposition` filenames and restricts `contentType`
  to PDF/PostScript.
- `hasLoggedOut` is applied from the session username on the next request.
- `POST /rest/login` returns 401 when credentials are not valid (HTML Login is
  unchanged).
- Post-login redirects compare absolute URLs to the configured webapp host, not
  the request `Host` header. With the default empty host, only relative paths
  are accepted, and the `Location` header is path-only so the container does
  not rewrite it from `Host`.
- Service REST authorizes `X-HTTP-Method-Override` using the override method.
- Generic entity REST update/create/store drops UserAccount password hash
  fields (`currentPassword`, `resetPassword`, salt, hash type). GET of
  UserAccount over Service REST and entity REST omits the same fields.
- Screen JSON responses (`Accept: application/json`) omit password and
  other credential fields from `currentParameters`.
- REST schema dumps (`entity.json` / swagger / raml) require the `REST_SCHEMA`
  permission (seeded on ADMIN). Swagger no longer sets `Access-Control-Allow-Origin: *`.
- Timestamped system-message HMAC rejects a repeated signature inside the
  window (atomic `putIfAbsent`).
- WebSocket endpoint ExecutionContext handling: each upgrade starts with a
  fresh context on the dispatch thread; handshake auth applies only to that
  connection.
- Client IP canonicalization for IPv6 (and IPv4 `:port`); `ipAllowed` uses the
  same matching for both. Embedded Jetty still reads `X-Forwarded-Proto` but
  does not take the client address from `X-Forwarded-For`.
- ElFinder: `component://` and `file:` roots remain browsable; write commands
  on those roots are refused when `instance_purpose` is production. Directory
  delete and entry names are cleaned up.
- Login keys stay hashed values from `getLoginKey()` for the current user.
  Generic entity REST does not create or list `UserLoginKey`.
- Auto Screen, Data Edit, Data Import, and `put#EntitySyncData` refuse
  identity-admin and secret-config entities (UserGroupMember, ArtifactAuthz,
  UserAuthcFactor, UserPasswordHistory, EmailServer, and similar). UserAccount
  remains available through Data Edit. System/Security screens are unchanged.
- DataSnapshot download, delete, import, and upload take a single path segment
  under `db/snapshot/`.
- Login redirects reject CR/LF in the path; `email_allowed_hosts` suffix match
  is DNS-only (IPv4 fragments are exact).
- A leftover `resetPassword` with no `resetPasswordSetDate` is treated as
  expired (`password.@email-expire-hours`).
- `PATCH /rest/s1/moqui/users` identity fields (`disabled`, `username`,
  `emailAddress`, and similar) require the ADMIN group. `MOQUI_API` ALL can
  still update display fields. EmailServer host/port/password writes through
  Service REST also require ADMIN.
- System/Security: membership in `user_privileged_groups` (default ADMIN,
  ADMIN_ADV) and grants of `user_sealed_permissions` (tool-gate permissions
  plus ADMIN_PASSWORD, ElasticRemote, KibanaRemote, REST_SCHEMA) require the
  caller to already hold that group or permission. Both lists are conf
  properties. Seed/install is unchanged.
- `email_allowed_hosts` (empty by default) limits the hosts poll/send may
  connect to. Recipient filtering remains `EmailServer.allowedToDomains`.
- `send#SystemMessageRest` signs `SmatHmacSha256` and `SmatHmacSha256Timestamp`.
  `/rest/sm` returns JSON `{systemMessageIdList:[...]}` so send can store
  `remoteMessageId`. `SmatNone` is real no-auth ingest (`loginAnonymousIfNoUser`).
- Accounts: `disable#UserAccount` stays in effect through failed logins and
  password changes, until an admin enables the account. A password change does
  not end the disabled window after failed logins early. Invalid second factor
  codes count as failed logins.
- `reset#Password` no longer changes `requirePasswordChange`, so
  `password.@email-require-change` is not used any more (a reset password can
  only be used to change the password).
- Saved finds and selected columns: the `formSaveFind` and `formSelectColumns`
  transitions need a user and the session token, like other transitions that
  write data. Custom form-list macros should include `moquiSessionToken`. A user
  can schedule or make default only a find they have. Deleting a find deletes
  its schedules.
- A saved find scheduled by a user is rendered with that user's authorization,
  and is not sent if they may not view the screen or can't login (disabled
  account, expired password). The log has a warning for each one.
- URL parameter values in screen links may be empty or contain `=`.
- Entity-auto calls (`create#`, `update#`, `store#`) from a transition: name
  nested records in `in-map` to store them. There and in Entity REST they are those
  of relationships declared on the entity; use a service for others. A service
  looks up the record for an `EntityValue` parameter by its ID fields.
- Forms and data documents kept in the database: conditions, calculated fields and
  similar settings now need the `GROOVY_SHELL_WEB` permission to change. Plain text
  and `${fieldName}` do not. Existing records and data loads are unchanged.
- Wiki pages and attachments with a template type (like `ftl` or `gstring`), and a
  space with its root page somewhere other than `WikiSpace/`, need the
  `GROOVY_SHELL_WEB` permission to save. Existing pages are shown as before.
  This includes cloning a space that has such pages.
- The `mantle.content.root` and `mantle.content.large.root` preferences are set by
  system property or for a user group, not by a user for themselves; one stored for a
  single user is not read any more. After a change of the content root the next edit of
  a product or category text makes a new file under the current root.
- ServiceLoadRunner transitions need the `SERVICE_LOAD_RUNNER` permission, and the filter
  map in Data Export needs `GROOVY_SHELL_WEB`.
- Locations of product and category content are under a content root, `dbresource://`, or
  the `screen` directory of a component. Template locations in store and party settings and
  `SubscreensItem` locations are `component://` locations. Others, and theme resources and
  store settings with expressions, need `GROOVY_SHELL_WEB` to change. Stored locations go on
  working, and data loads are unchanged.
- Changes to user accounts from a screen or REST are for the user's own profile, or need the
  `ADMIN_PASSWORD` permission. Services that call the account services are not affected.
- Login fields of an account in one of the `user_privileged_groups` are changed by the user of
  the account or a member of that group. For administrator groups of applications see
  `user_application_admin_groups` above. When
  no member of a group is left to do it, change such an account with a data load.
- POP Commerce, POP REST Store and My Account use the party and user of the session, and the
  records of that party: addresses, phone numbers, payment methods, the cart in the session,
  requests, messages, events, tasks, time entries and expense invoices. For more than that use
  a service or the application screens. An expense invoice is changed while it is Incoming, and
  a cart item with quantity zero is removed. These components, SimpleScreens and mantle-usl are
  to be updated together with the framework. Installations with their own copies of these
  screens and services should take over the changes; a copy of `pop.rest.xml` should use the
  promo code services in `popstore.CartServices`.
- New permission `PARTY_PRIVATE_ADMIN`, for changes to another party called directly from a
  screen or REST: roles and relationships, user accounts, merging, party content and files,
  contact information and payment methods. One's own party needs no permission. The property
  `mantle_party_private_check` has what to do for a user without it:
  - `log` (default in 4.0.x): the change is made as before, and there is a line in the log with
    the user, the service (or transition or REST path) and the party
  - `refuse`: the change is refused. Any other value is the same, with a warning in the log.
    This will be the default in a later release.

  Before using `refuse` look in the log for `PARTY_PRIVATE_ADMIN needed` over a time of normal
  use, and grant the permission to the user groups that need it. It is in the `seed-initial`
  data for ADMIN, MarbleErpAdmin, POP_COMMERCE_ADMIN, PopcAdminPurchasing,
  PopcAdminPurchasingSup, PopcAdminSales and PopcAdminSalesSup. That
  data is not loaded in an upgrade, so for an existing database load these records, without
  those for groups you don't have:

  ```xml
  <entity-facade-xml type="seed-initial">
      <moqui.security.UserPermission userPermissionId="PARTY_PRIVATE_ADMIN" description="Change Records of Other Parties"/>
      <moqui.security.UserGroupPermission userGroupId="ADMIN" userPermissionId="PARTY_PRIVATE_ADMIN" fromDate="0"/>
      <moqui.security.UserGroupPermission userGroupId="MarbleErpAdmin" userPermissionId="PARTY_PRIVATE_ADMIN" fromDate="0"/>
      <moqui.security.UserGroupPermission userGroupId="POP_COMMERCE_ADMIN" userPermissionId="PARTY_PRIVATE_ADMIN" fromDate="0"/>
      <moqui.security.UserGroupPermission userGroupId="PopcAdminPurchasing" userPermissionId="PARTY_PRIVATE_ADMIN" fromDate="0"/>
      <moqui.security.UserGroupPermission userGroupId="PopcAdminPurchasingSup" userPermissionId="PARTY_PRIVATE_ADMIN" fromDate="0"/>
      <moqui.security.UserGroupPermission userGroupId="PopcAdminSales" userPermissionId="PARTY_PRIVATE_ADMIN" fromDate="0"/>
      <moqui.security.UserGroupPermission userGroupId="PopcAdminSalesSup" userPermissionId="PARTY_PRIVATE_ADMIN" fromDate="0"/>
  </entity-facade-xml>
  ```
- In XML Actions `service-call.@out-map` with the name of a parameter of the web request has
  only the result of the service, it is not added to the value of the parameter. The same goes
  for `entity-find-one.@value-field` with a path like `name.field`.
- `include-screen` and `render-mode.text` locations are resources of this server,
  without `..` in the path. Uploaded file names with `..` in a path are refused.
- `emailScreenAsync` and `emailScreenUserAsync` are normal POST transitions and
  send the parameters in their forms. In `send#EmailTemplate` names of service
  parameters in `bodyParameters` are ignored, and attachment file names are text.
- Sessions: a permanently disabled or terminated account ends its sessions and WebSocket
  connections, a removed login key ends the sessions using it. An account disabled for a time after failed
  logins keeps its sessions. An authentication code or required password change is to be
  done within 30 minutes after the password, and a reset password always asks for a new one.
- A password change checks `ipAllowed` like a login does. Authentication codes are sent up to
  10 times per hour for each factor, and before login the address they go to is partly hidden.
- Screen parameters kept for the next request are not used as login credentials, and are not
  kept from a request started by another site.
- The `/elastic` and `/kibana` proxies use `MoquiProxyServlet`, which does not send Moqui
  cookies, tokens and login credentials to the proxied server. A webapp configuration with its
  own proxy servlet can use the same class.
- Login as another user is in the entity audit log. For `print#ResourceDocument` from REST use
  a `component://` or `dbresource://` location.
- The `screen.url` and `screen.find.path` caches have a size limit (`max-elements`),
  and `screen.url` keeps only paths that exist and have no extra path elements.
- Data Import remote `location=` (http/https/ftp) is refused when
  `instance_purpose` is production.
- Artifact tarpit hit windows use milliseconds (`maxHitsDuration` seconds).
- WebSocket handshake Origin must be empty, same-origin, or in CORS
  `allow-origins`.
- Upload executable check also treats `#!` as executable (ZIP/JAR still allowed).
- `simplifyRequestParameters` (body-only) decodes query-string names before
  comparing them to the parameter map.
- HMAC replay cache is `type="distributed"` (effective when a distributed
  factory is configured).
- `XmlAction.checkCondition` ran the condition script twice; it now runs once.
- System message HMAC signatures (`SmatHmacSha256`, `SmatHmacSha256Timestamp`)
  are compared in constant time.
- ElFinder: a target that does not decode or that leaves the resource root is
  now `errFileNotFound` instead of falling back to the root, and `rm`, `rename`
  and `put` on the root itself are refused.
- `ArtifactHit.parameterString` leaves out parameters by case-insensitive name
  match for passwords, secrets, tokens, credentials, API keys, OTP/auth codes
  and `sql`, not just names containing lowercase `password`.
- Entity-auto services with the unimplemented verbs `update-expire`,
  `delete-expire`, `find` and `find-one` now throw instead of silently doing nothing.
- `get#EntitySyncData` applies each entity's own `includeFilterList` (before it
  used the service-level parameter), which changes which records sync.
- `SimpleEtl.addConfiguration` transformers now run (the copied configuration
  was not marked as having transformers).
- `Header.html.ftl` (webroot) emits a script or style sheet once when both the
  theme and the screen name it.

## Release 4.0.0 - 27 Feb 2026

Moqui framework v4.0.0 is a major new release with massive changes some of which
are breaking changes. All users are advised to upgrade to benefit from all the
new features, security fixes, upgrades, performance improvements and so on.

### Major Changes

#### Java Upgrade to Version 21 (Incompatible Change)

Moqui Framework now requires Java 21. This provides improved performance,
long-term support, and access to modern JVM features, while removing legacy
APIs. All custom code and components must be validated against Java 21 to ensure
compatibility.

As part of this work:

- Remove deprecated finalize methods no longer applicable in JDK21.
- Lots of code improvements to comply with JDK21.

#### Groovy upgrade to version 5 (Incompatible Change)

Groovy 5 in combination with newer JDK21 is more strict in @CompileStatic. There
were illegal bytecodes being generated, and it has to do with accessing fields
from inner classes.

Another change is that Groovysh is removed. Therefore, the terminal interface
was rewritten from scratch using a different architecture based on
`groovy.lang.GroovyShell`. This led to both Screen changes (in runtime) and
backend changes.

#### Change EntityValue API (Breaking Change)

Change `EntityValue.getEntityName()` to `EntityValue.resolveEntityName()` and
`EntityValue.getEntityNamePretty()` to `EntityValue.resolveEntityNamePretty()`.

Groovy 4+ introduced a change in the way property to method mapping happens as
[documented](https://groovy-lang.org/style-guide.html#_getters_and_setters).

This introduced a bug that occurs when querying an entity that has a field named
`entityName`. The bug occurs because the query returns an object of type
`org.moqui.entity.EntityValue`. The problem is that the EntityValue class has a
method called getEntityName() and as per the groovy 4+ behavior this function is
called when trying to access a field named `entityName`. Sample code:

```
def someMember = ec.entity
    .find('moqui.entity.view.DbViewEntityMember')
    .condition(...)
    .one()
someMember.entityName // BUG returns .getEntityName(), not .get('entityName')
```

#### Upgrade to Jetty version 12.1 and EE 11

This is a major migration. It bumps jetty to version 12.1 and also servlet
related packages (websocket, webapp, proxy) to jakarta EE 11.

The upgrade broke the existing custom moqui class loaders, and required
significant refactoring of class loaders and webapp structure (e.g.
WebAppContext, Session Handling, etc ...)

Impact on developers:

Any custom work for jetty should be upgraded to the new versions compatible with
jetty 12.1 and jakarta EE 11

#### Upgrade all javax libraries to jakarta

All libraries including commons-fileupload, xml.bind-api, activation, mail,
websocket, servlets (6.1), and others are all migrated to their jakarta
equivalents. As part of this exercise, many deprecated, old or irrelevant / not
used dependencies were removed. This change required refactoring critical moqui
facades and core API to comply with the switch to Jakarta.

Any custom work for older javax should be upgraded where applicable to use the
jakarta equivalent libraries.

#### Integration with the New Bitronix Fork (Incompatible Change)

Moqui Framework now depends on the actively maintained Bitronix fork at:
https://github.com/moqui/bitronix

The current integrated version is 4.0.0-BETA1, with stabilization ongoing.

This fork includes:

- Major modernization and cleanup
- Jakarta namespace migration
- JMS namespace migration
- Important bug fixes and stability improvements
- Legacy Bitronix artifacts are no longer supported.
- Deployments must remove old Bitronix dependencies.

#### Migration From javax.transaction to jakarta.transaction (BREAKING CHANGE)

Moqui has migrated all transaction-related imports and internal APIs from
javax.transaction.* to jakarta.transaction.*, following changes in the new
Bitronix fork.

Impact on developers:

- Any code referencing javax.transaction.* must update imports to
  jakarta.transaction.*.
- Affects transaction facade usage, user transactions, and service-layer
  transaction management.
- If using custom transaction API, then compilation failures should be expected
  until imports are updated. This does not impact projects that are purely
  depending on moqui facades without accessing the underlying APIs

This aligns Moqui with the Jakarta EE namespace changes and the newer Bitronix
transaction manager.

#### Upgrade Infrastructure

- Postgres to version 18.1
- MySQL to version 9.5
- Remove docker compose "version" obsolete key
- Upgrade opensearch to 3.4.0
- Upgrade java in docker to eclipse-temurin:21
- Switch jwilder/nginx-proxy to nginxproxy/nginx-proxy

These upgrades require careful planning when migrating to moqui V4. It is
recommended to delete elastic / open search and reindex, and to switch
from elasticsearch to opensearch. Also ensure an upgrade path for your chosen
database.

Also, in newer versions of docker, the "version" key is obsolete, so ensure
updating installed docker so that it works without the "version" setting.

#### Gradle Wrapper Updated to 9.2 (BREAKING CHANGE)

The framework now builds using Gradle 9.2, bringing:

- Faster builds
- Stricter validation and deprecation cleanup

Changes included:
- Refactored property assignments and function calls to satisfy newer Gradle immutability rules.
- Replaced deprecated exec {} blocks with Groovy execute() usage (Windows support still being refined).
- Updated and corrected dependency declarations, including replacing deprecated modules and fixing invalid version strings.
- Numerous misc. updates required by Gradle 9.x API changes.
- Unified dependencyUpdates settings

This upgrade required significant modifications to component build scripts.

Given the upgrade to gradle, Java and bitronix, the following community components were upgraded to comply with new requirements:
- HiveMind
- PopCommerce
- PopRestStore
- example
- mantle-braintree
- mantle-usl
- moqui-camel
- moqui-cups
- moqui-fop
- moqui-hazelcast
- moqui-image
- moqui-orientdb
- moqui-poi
- moqui-runtime
- moqui-sftp
- moqui-sso
- moqui-wikitext
- start

### New Features

- Upgrade groovy to version 5
- Upgrade to JDK21 by default
- Upgrade to Apache Shiro 2, no longer using INI factory, but rather INI environment classes
- Upgrade to jetty 2.1 and jakarta EE 11
- Upgrade docker infrastructure including opensearch, mysql, postgres to latest
- Upgrade all dependencies to their latest versions
- Switch from Thread.getId() to Thread.threadId() to work on both virtual and platform threads

## Release 3.9.9 - 25 Feb 2026

Moqui Framework 3.9.9 is a minor new feature and bug fix release, but mostly a maintenance release for the Moqui Framework 
4.0.0 release series.

For a complete list see the commit log:

https://github.com/moqui/moqui-framework/compare/v3.0.0...v3.9.9

## Release 3.1.0 - Canceled release

## Release 3.0.0 - 31 May 2022

Moqui Framework 3.0.0 is a major new feature and bug fix release with some changes that are not backward compatible.

Java 11 is now the minimum Java version required. For development and deployment make sure Java 11 is installed
(such as openjdk-11-jdk or adoptopenjdk-11-openj9 on Linux), active (on Linux use 'sudo update-alternatives --config java'),
and that JAVA_HOME is set to the Java 11 JDK install path (for openjdk-11-jdk on Linux: /usr/lib/jvm/java-11-openjdk-amd64).

In this release the old moqui-elasticsearch component with embedded ElasticSearch is no longer supported. Instead, the new
ElasticFacade is included in the framework as a client to an external OpenSearch or ElasticSearch instance which can be 
installed in runtime/opensearch or runtime/elasticsearch and automatically started/stopped in a separate process by the
MoquiStart class (executable WAR, not when WAR file dropped into Servlet container).

For search the recommended versions for this release are OpenSearch 1.3.1 (https://opensearch.org/) or ElasticSearch 7.10.2.
For ElasticSearch this is the last version released under the Apache 2.0 license).

Now that JavaScript/CSS minify and certain other issues with tools have been resolved, Gradle 7+ is supported.   

This is a brief summary of the changes since the last release, for a complete list see the commit log:

https://github.com/moqui/moqui-framework/compare/v2.1.3...v3.0.0

### Non Backward Compatible Changes

- Java 11 is now required, updated from Java 8
- Updated Spock to 2.1 and with that update now using JUnit Platform and JUnit 5 (Jupiter); with this update old JUnit 4
  test annotations and such are supported, but JUnit 4 TestSuite implementations need to be updated to use the new 
  JUnit Platform and Jupiter annotations
- Library updates have been done that conflict with ElasticSearch making it impossible to run embedded
- XMLRPC support had been partly removed years ago, is now completely removed
- CUPS4J library no longer included in moqui-framework, use the moqui-cups component to add this functionality
- Network printing services (org.moqui.impl.PrintServices) are now mostly placeholders that return error messages if used, CUPS4J
  library and services that depend on it are now in the moqui-cups tool component
- H2 has non-backward compatible changes, including VALUE now being a reserved word; the Moqui Conf XML file now supports
  per-database entity and field name substitution to handle this and similar future issues; the main issue this cannot
  solve is with older H2 database files that have columns named VALUE, these may need to be changes to THE_VALUE using
  an older version of H2 before updating (this is less common as H2 databases are not generally retained long-term) 

### New Features

- Recommended Gradle version is 7+ with updates to support the latest versions of Gradle
- Updated Jetty to version 10 (which requires Java 11 or later)
- MFA support for login and update password in screens and REST API with factors including authc code by email and SMS, 
  TOTP code (via authenticator app), backup codes; can set a flag on UserGroup to require second factor for all users in
  the group, and if any user has any additional factor enable then a second factor will be required
- Various security updates including vulnerabilities in 3rd party libraries (including Log4j, Jackson, Shiro, Jetty), 
  and some in Moqui itself including XSS vulnerabilities in certain error cases and other framework generated 
  messages/responses based on testing with OWASP Zap and two commercial third party reviews (done by larger Moqui users)
- Optimization for startup-add-missing to get meta data for all tables and columns instead of per entity for much faster startup
  when enabled; default for runtime-add-missing is now 'false' and startup-add-missing is now 'true' for all DBs including H2
- View Entity find improvements
  - correlated sub-select using SQL LATERAL (mysql8, postgres, db2) or APPLY (mssql and oracle; not yet implemented)
  - extend the member-entity.@sub-select attribute with non-lateral option where not wanted, is used by default as is best for how
    sub-select is commonly used in view entities
  - entity find SQL improvements for view entities where a member entity links to another member-entity with a function on a join field
  - support entity-condition in view-entity used as a sub-select, was being ignored before
- Improvements to DataDocument generation for a DataFeed to handle very large database tables to feed to ES or elsewhere,
  including chunking and excluding service parameters from the per ExecutionContext instance service call history  
- DataFeed and DataDocument support for manual delete of documents and automatic delete on primary entity record delete
- Scheduled screen render to send regular reports to users by email (simple email with CSV or XSLT attachment) using 
  saved finds on any form-list based screen
- For entity field encryption default to PBEWithHmacSHA256AndAES_128 instead of PBEWithMD5AndDES, and add configuration
  options for old field encrypt settings (algo, key, etc) to support changing settings, with a service to re-encrypt all 
  encrypted fields on all records, or can re-encrypt only when data is touched (as long as all old settings are retained,
  the framework will attempt decrypt with each)
- Groovy Shell screen added to the Tools app (with special permission), an interactive Groovy Console for testing in 
  various environments and for fixing certain production issues

### Bug Fixes

- H2 embedded shutdown hook removal updated, no more Bitronix errors on shutdown from H2 already having been terminated

## Release 2.1.3 - 07 Dec 2019

Moqui Framework 2.1.3 is a patch level new feature and bug fix release.

There are only minor changes and fixes in this release. For a complete list of changes see:

https://github.com/moqui/moqui-framework/compare/v2.1.2...v2.1.3

This is the last release where the moqui-elasticsearch component for embedded ElasticSearch will be supported. It is
being replaced by the new ElasticFacade included in this release.

### New Features

- Java 11 now supported with some additional libraries (like javax.activation) included by default; some code changes
  to address deprecations in the Java 11 API but more needed to resolve all for better future compatibility
  (in other words expect deprecation warnings when building with Java 11) 
- Built-in ElasticSearch client in the new ElasticFacade that uses pooled HTTP connections with the Moqui RestClient
  for the ElasticSearch JSON REST API; this is most easily used with Groovy where you can use the inline Map and List
  syntax to build what becomes the JSON body for search and other requests; after this release it will replace the old
  moqui-elasticsearch component, now included in the framework because the large ES jar files are no longer required
- RestClient improvements to support an externally managed RequestFactory to maintain a HttpClient across requests
  for connection pooling, managing cookies, etc 
- Support for binary render modes for screen with new ScreenWidgetRender interface and screen-facade.screen-output
  element in the Moqui Conf XML file; this was initially implemented to support an xlsx render mode implemented in
  the new moqui-poi tool component
- Screen rendering to XLSX file with one sheet to form-list enabled with the form-list.@show-xlsx-button attribute,
  the XLS button will only show if the moqui-poi tool component is in place
- Support for binary rendered screen attachments to emails, and reusable emailScreenAsync transition and EmailScreenSection
  to easily add a form to screens to send the screen render as an attachment to an outgoing email, rendered in the background
- WikiServices to upload and delete attachments, and delete wiki pages; improvements to clone wiki page

## Release 2.1.2 - 23 July 2019

Moqui Framework 2.1.2 is a patch level new feature and bug fix release.

There are only minor changes and fixes in this release. For a complete list of changes see:

https://github.com/moqui/moqui-framework/compare/v2.1.1...v2.1.2

### New Features

- Service include for refactoring, etc with new services.service-include element
- RestClient now supports retry on timeout for call() and 429 (velocity) return for callFuture()
- The general worker thread pool now checks for an active ExecutionContext after each run to make sure destroyed
- CORS preflight OPTIONS request and CORS actual request handling in MoquiServlet
    - headers configured using cors-preflight and cors-actual types in webapp.response-header elements with default headers in MoquiDefaultConf.xml
    - allowed origins configured with the webapp.@allow-origins attribute which defaults the value of the 'webapp_allow_origins'
      property or env var for production configuration; default to empty which means only same origin is allowed
- Docker and instance management monitoring and configuration option improvements, Postgres support for database instances
- Entity field currency-amount now has 4 decimal digits in the DB and currency-precise has 5 decimal digits for more currency flexibility
- Added minRetryTime to ServiceJob to avoid immediate and excessive retries
- New Gradle tasks for managing git tags
- Support for read only clone datasource configuration and use (if available) in entity finds

### Bug Fixes

- Issue with DataFeed Runnable not destroying the ExecutionContext causing errors to bleed over
- Fix double content type header in RestClient in certain scenarios

## Release 2.1.1 - 29 Nov 2018

Moqui Framework 2.1.1 is a patch level new feature and bug fix release.

While this release has new features maybe significant enough to warrant a 2.2.0 version bump it is mostly refinements and 
improvements to existing functionality or to address design limitations and generally make things easier and cleaner. 

There are various bug fixes and security improvements in this release. There are no known backward compatibility issues since the 
last release but there are minor cases where default behavior has changed (see detailed notes). 

### New Features

- Various library updates (see framework/build.gradle for details)
- Updated to Gradle 4 along with changes to gradle files that require Gradle 4.0 or later
- In gradle addRuntime task create version.json files for framework/runtime and for each component, shown on System app dashboard
- New gradle gitCheckoutAll task to bulk checkout branches with option to create
- New default/example Procfile, include in moqui-plus-runtime.war

##### Web Facade and HTTP

- RestClient improvements for background requests with a Future, retry on 429 for velocity limited APIs, multipart requests, etc
- In user preferences support override by Java system property (or env var if default-property declared in Moqui Conf XML)
- Add WebFacade.getRequestBodyText() method, use to get body text more easily and now necessary as WebFacade reads the body for all 
  requests with a text content type instead of just application/json or text/json types as before
- Add email support for notifications with basic default template, enabled only per user for a specific NotificationTopic
- Add NotificationTopic for web (screen) critical errors
- Invalidate session before login (with attributes copy to new session) to mitigate session fixation attacks
- Add more secure defaults for Strict-Transport-Security, Content-Security-Policy, and X-Frame-Options

##### XML Screen and Form

- Support for Vue component based XML Screens using a .js file and a .vuet file that gets merged into the Vue component as the 
  template (template can be inline in the .js file); for an example see the DynamicExampleItems.xml screen in the example component
- XML Screen and WebFacade response headers now configurable with webapp.response-header element in Moqui Conf XML
- Add moqui-conf.screen-facade.screen and screen.subscreens-item elements that override screen.subscreens.subscreens-item elements 
  within a screen definition so that application root screens can be added under webroot and apps in a MoquiConf.xml file in a 
  component or in the active Moqui Conf XML file instead of using database records
- Add support for 'no sub-path' subscreens to extend or override screens, transitions, and resources under the parent screen by 
  looking first in each no sub-path subscreen for a given screen path and if not found then look under the parent screen; for 
  example this is used in the moqui-org component for the moqui.org web-site so that /index.html is found in the moqui-org 
  component and so that /Login resolves to the Login.xml screen in the moqui-org component instead of the default one under webroot
- Add screen path alias support configured with ScreenPathAlias entity records
- Now uses URLDecoder for all screen path segments to match use of URLEncoder as default for URL encoding in output
- In XML Screen transition both service-call and actions are now allowed, service-call runs first


- Changed Markdown rendering from Pegdown to flexmark-java to support CommonMark 0.28, some aspects of GitHub Flavored Markdown,
  and automatic table of contents
- Add form-single.@pass-through-parameters attribute to create hidden inputs for current request parameters
- Moved validate-* attributes from XML Form field element to sub-field elements so that in form-list different validation can be
  done for header, first-/second-/last-row, and default-/conditional-field; as part of this the automatic validate settings from
  transition.service-call are now set on the sub-field instead of the field element

##### Service Facade

- Add seca.@id and eeca.@id attributes to specify optional IDs that can be used to override or disable SECAs and EECAs
- SystemMessage improvements for security, HTTP receive endpoint, processing/etc timeouts, etc
- Service semaphore concurrency improvements, support for semaphore-name which defaults to prior behavior of service name

##### Entity Facade

- Add eeca.set-results attribute to set results of actions in the fields for rules run before entity operation
- Add entity.relationship.key-value element for constants on join conditions 
- Authorization based entity find filters are now applied after view entities are trimmed so constraints are only added for 
  entities actually used in the query
- EntityDataLoader now supports a create only mode (used in the improved Data Import screen in the Tools app, usable directly)
- Add mysql8 database conf for new MySQL 8 JDBC driver

### Bug Fixes

- Serious bug in MoquiAuthFilter where it did not destroy ExecutionContext leaving it in place for the next request using that 
  thread; also changed MoquiServlet to better protect against existing ExecutionContext for thread; also changed WebFacade init
  from HTTP request to remove current user if it doesn't match user authenticated in session with Shiro, or if no user is 
  authenticated in session
- MNode merge methods did not properly clear node by name internal cache when adding child nodes causing new children to show up
  in full child node list but not when getting first or all children by node name if they had been accessed by name before the merge
- Fix RestClient path and parameter encoding
- Fix RestClient basic authentication realm issue, now custom builds Authorization request header
- Fix issue in update#Password service with reset password when UserAccount has a resetPassword but no currentPassword
- Disable default geo IP lookup for Visit records because the freegeoip service has been discontinued
- Fix DataFeed trigger false positives for PK fields on related entities included in DataDocument definitions
- Fix transaction response type screen-last in vuet/vapps mode, history wasn't being maintained server side

## Release 2.1.0 - 22 Oct 2017

Moqui Framework 2.1.0 is a minor new feature and bug fix release.

Most of the effort in the Moqui Ecosystem since the last release has been on the business artifact and application levels. Most of
the framework changes have been for improved user interfaces but there have also been various lower level refinements and 
enhancements. 

This release has a few bug fixes from the 2.0.0 release and has new features like DbResource and WikiPage version management, 
a simple tool for ETL, DataDocument based dynamic view entities, and various XML Screen and Form widget options and usability 
improvements. This release was originally planned to be a patch level release primarily for bug fixes but very soon after the 2.0.0 
release work start on the Vue based client rendering (SPA) functionality and various other new features that due to business deals 
progressed quickly.

The default moqui-runtime now has support for hybrid static/dynamic XML Screen rendering based on Vue JS. There are various changes 
for better server side handling but most changes are in moqui-runtime. See the moqui-runtime release notes for more details. 
Some of these changes may be useful for other client rendering purposes, ie for other client side tools and frameworks.

### Non Backward Compatible Changes

- New compile dependency on Log4J2 and not just SLF4J
- DataDocument JSON generation no longer automatically adds all primary key fields of the primary entity to allow for aggregation
  by function in DataDocument based queries (where DataDocument is used to create a dynamic view entity); for ElasticSearch indexing
  a unique ID is required so all primary key fields of the primary entity should be defined
- The DataDocumentField, DataDocumentCondition, and DataDocumentLink entities now have an artificial/sequenced secondary key instead 
  of using another field (fieldPath, fieldNameAlias, label); existing tables may work with some things but reloading seed data will
  fail if you have any DataDocument records in place; these are typically seed data records so the easiest way to update/migrate
  is to drop the tables for DataDocumentField/Link/Condition entities and then reload seed data as normal for a code update
- If using moqui-elasticsearch the index approach has changed to one index per DataDocument to prep for ES6 and improve the
  performance and index types by field name; to update an existing instance it is best to start with an empty ES instance or at
  least delete old indexes and re-index based on data feeds
- The default Dockerfile now runs the web server on port 80 instead of 8080 within the container

### New Features

- Various library updates
- SLF4J MDC now used to track moqui_userId and moqui_visitorId for logging
- New ExecutionContextFactory.registerLogEventSubscriber() method to register for Log4J2 LogEvent processing, initially used in the
  moqui-elasticsearch component to send log messages to ElasticSearch for use in the new LogViewer screen in the System app
- Improved Docker Compose samples with HTTPS and PostgreSQL, new file for Kibana behind transparent proxy servlet in Moqui
- Added MoquiAuthFilter that can be used to require authorization and specified permission for arbitrary paths such as servlets;
  this is used along with the Jetty ProxyServlet$Transparent to provide secure access to things server only accessible tools like
  ElasticSearch (on /elastic) and Kibana (on /kibana) in the moqui-elasticsearch component
- Multi service calls now pass results from previous calls to subsequent calls if parameter names match, and return results
- Service jobs may now have a lastRunTime parameter passed by the job scheduler; lastRunTime on lock and passed to service is now
  the last run time without an error
- view-entity now supports member-entity with entity-condition and no key-map for more flexible join expressions
- TransactionCache now handles more situations like using EntityListIterator.next() calls and not just getCompleteList(), and 
  deletes through the tx cache are more cleanly handled for records created through the tx cache
- ResourceReference support for versions in supported implementations (initially DbResourceReference)
- ResourceFacade locations now support a version suffix following a hash
- Improved wiki services to track version along with underlying ResourceReference
- New SimpleEtl class plus support for extract and load through EntityFacade
- Various improvements in send#EmailTemplate, email view tracking with transparent pixel image
- Improvements for form-list aggregations and show-total now supports avg, count, min, max, first, and last in addition to sum
- Improved SQLException handling with more useful messages and error codes from database
- Added view-entity.member-relationship element as a simpler alternative to member-entity using existing relationships
- DataDocumentField now has a functionName attribute for functions on fields in a DataDocument based query 
- Any DataDocument can now be treated as an entity using the name pattern DataDocument.${dataDocumentId}
- Sub-select (sub-query) is now supported for view-entity by a simple flag on member-entity (or member-relationship); this changes
  the query structure so the member entity is joined in a select clause with any conditions for fields on that member entity put
  in its where clause instead of the where clause for the top-level select; any fields selected are selected in the sub-select as
  are any fields used for the join ON conditions; the first example of this is the InvoicePaymentApplicationSummary view-entity in
  mantle-usl which also uses alias.@function and alias.complex-alias to use concat_ws for combined name aliases
- Sub-select also now supported for view-entity members of other view entities; this provides much more flexibility for functions
  and complex-aliases in the sub-select queries; there are also examples of this in mantle-usl
- Now uses Jackson Databind for JSON serialization and deserialization; date/time values are in millis since epoch

### Bug Fixes

- Improved exception (throwable) handling for service jobs, now handled like other errors and don't break the scheduler
- Fixed field.@hide attribute not working with runtime conditions, now evaluated each time a form-list is rendered
- Fixed long standing issue with distinct counts and limited selected fields, now uses a distinct sub-select under a count select
- Fixed long standing issue where view-entity aliased fields were not decrypted
- Fixed issue with XML entity data loading using sub-elements for related entities and under those sub-elements for field data
- Fixed regression in EntityFind where cache was used even if forUpdate was set
- Fixed concurrency issue with screen history (symptom was NPE on iterator.next() call)

## Release 2.0.0 - 24 Nov 2016

Moqui Framework 2.0.0 is a major new feature and bug fix release, with various non backward compatible API and other changes.

This is the first release since 1.0.0 with significant and non backwards compatible changes to the framework API. Various deprecated
methods have been removed. The Cache Facade now uses the standard javax.cache interfaces and the Service Facade now uses standard 
java.util.concurrent interfaces for async and scheduled services. Ehcache and Quartz Scheduler have been replaced by direct, 
efficient interfaces implementations.

This release includes significant improvements in configuration and with the new ToolFactory functionality is more modular with
more internals exposed through interfaces and extendable through components. Larger and less universally used tool are now in 
separate components including Apache Camel, Apache FOP, ElasticSearch, JBoss KIE and Drools, and OrientDB.

Multi-server instances are far better supported by using Hazelcast for distributed entity cache invalidation, notifications,
caching, background service execution, and for web session replication. The moqui-hazelcast component is pre-configured to enable
all of this functionality in its MoquiConf.xml file. To use add the component and add a hazelcast.xml file to the classpath with
settings for your cluster (auto-discover details, etc).

Moqui now scales up better with performance improvements, concurrency fixes, and Hazelcast support (through interfaces other 
distributed system libraries like Apache Ignite could also be used). Moqui also now scales down better with improved memory 
efficiency and through more modular tools much smaller runtime footprints are possible.

The multi-tenant functionality has been removed and replaced with the multi-instance approach. There is now a Dockerfile included
with the recommended approach to run Moqui in Docker containers and Docker Compose files for various scenarios including an
automatic reverse proxy using nginx-proxy. There are now service interfaces and screens in the System application for managing
multiple Moqui instances from a master instance. Instances with their own database can be automatically provisioned using 
configurable services, with initial support for Docker containers and MySQL databases. Provisioning services will be added over time
to support other instance hosts and databases, and you can write your own for whatever infrastructure you prefer to use.

To support WebSocket a more recent Servlet API the embedded servlet container is now Jetty 9 instead of Winstone. When running 
behind a proxy such as nginx or httpd running in the embedded mode (executable WAR file) is now adequate for production use.

If you are upgrading from an earlier version of Moqui Framework please read all notes about Non Backward Compatible Changes. Code,
configuration, and database meta data changes may be necessary depending on which features of the framework you are using.

In this version Moqui Framework starts and runs faster, uses less memory, is more flexible, configuration is easier, and there are
new and better ways to deploy and manage multiple instances. A decent machine ($1800 USD Linux workstation, i7-6800K 6 core CPU) 
generated around 350 screens per second with an average response time under 200ms. This was running Moqui and MySQL on the same 
machine with a JMeter script running on a separate machine doing a 23 step order to ship/bill process that included 2 reports 
(one MySQL based, one ElasticSearch based) and all the GL posting, etc. The load simulated entering and shipping (by internal users) 
around 1000 orders/minute which would support thousands of concurrent internal or ecommerce users. On larger server hardware and 
with some lower level tuning (this was on stock/default Linux, Java 8, and MySQL 5.7 settings) a single machine could handle 
significantly more traffic.  

With the latest framework code and the new Hazelcast plugin Moqui supports high performance clusters to handle massive loads. The 
most significant limit is now database performance as we need a transactional SQL database for this sort of business process 
(with locking on inventory reservations and issuances, GL posting, etc as currently implemented in Mantle USL).

Enjoy!

### Non Backward Compatible Changes

- Java JDK 8 now required (Java 7 no longer supported)
- Now requires Servlet Container supporting the Servlet 3.1 specification
- No longer using Winstone embedded web server, now using Jetty 9
- Multi-Tenant Functionality Removed
  - ExecutionContext.getTenant() and getTenantId() removed
  - UserFacade.loginUser() third parameter (tenantId) removed
  - CacheFacade.getCache() with second parameter for tenantId removed
  - EntityFacade no longer per-tenant, getTenantId() removed
  - TransactionInternal and EntityDatasourceFactory methods no longer have tenantId parameter
  - Removed tenantcommon entity group and moqui.tenant entities
  - Removed tenant related MoquiStart command line options
  - Removed tenant related Moqui Conf XML, XML Screen, etc attributes
- Entity Definitions
  - XSDs updated for these changes, though old attributes still supported
  - changed entity.@package-name to entity.@package
  - changed entity.@group-name to entity.@group
  - changed relationship.@related-entity-name to relationship.@related
  - changed key-map.@related-field-name to key-map.@related
  - UserField no longer supported (UserField and UserFieldValue entities)
- XML Screen and Form
  - field.@entry-name attribute replaced by field.@from attribute (more meaningful, matches attribute used on set element); the old
    entry-name attribute is still supported, but removed from XSD
- Service Job Scheduling
  - Quartz Scheduler has been removed, use new ServiceJob instead with more relevant options, much cleaner and more manageable
  - Removed ServiceFacade.getScheduler() method
  - Removed ServiceCallSchedule interface, implementation, and ServiceFacade.schedule() factory method
  - Removed ServiceQuartzJob class (impl of Job interface)
  - Removed EntityJobStore class (impl of JobStore interface); this is a huge and complicated class to handle the various 
    complexities of Quartz and was never fully working, had some remaining issues in testing
  - Removed HistorySchedulerListener and HistoryTriggerListener classes
  - Removed all entities in the moqui.service.scheduler and moqui.service.quartz packages
  - Removed quartz.properties and quartz_data.xml configuration files
  - Removed Scheduler screens from System app in tools component
  - For all of these artifacts see moqui-framework commit #d42ede0 and moqui-runtime commit #6a9c61e
- Externalized Tools
  - ElasticSearch (and Apache Lucene)
    - libraries, classes and all related services, screens, etc are now in the moqui-elasticsearch component
    - System/DataDocument screens now in moqui-elasticsearch component and added to tools/System app through SubscreensItem record
    - all ElasticSearch services in org.moqui.impl.EntityServices moved to org.moqui.search.SearchServices including:
      index#DataDocuments, put#DataDocumentMappings, index#DataFeedDocuments, search#DataDocuments, search#CountBySource
    - Moved index#WikiSpacePages service from org.moqui.impl.WikiServices to org.moqui.search.SearchServices
    - ElasticSearch dependent REST API methods moved to the 'elasticsearch' REST API in the moqui-elasticsearch component
  - Apache FOP is now in the moqui-fop tool component; everything in the framework, including the now poorly named MoquiFopServlet, 
    use generic interfaces but XML-FO files will not transform to PDF/etc without this component in place
  - OrientDB and Entity Facade interface implementations are now in the moqui-orientdb component, see its README.md for usage
  - Apache Camel along with the CamelServiceRunner and MoquiServiceEndpoint are now in the moqui-camel component which has a 
    MoquiConf.xml file so no additional configuration is needed
  - JBoss KIE and Drools are now in tool component moqui-kie, an optional component for mantle-usl; has MoquiConf to add ToolFactory
  - Atomikos TM moved to moqui-atomikos tool component
- ExecutionContext and ExecutionContextFactory
  - Removed initComponent(), destroyComponent() methods; were never well supported (runtime component init/destroy caused issues)
  - Removed getCamelContext() from ExecutionContextFactory and ExecutionContext, use getTool("Camel", CamelContext.class)
  - Removed getElasticSearchClient() from ExecutionContextFactory and ExecutionContext, use getTool("ElasticSearch", Client.class)
  - Removed getKieContainer, getKieSession, and getStatelessKieSession methods from ExecutionContextFactory and ExecutionContext, 
    use getTool("KIE", KieToolFactory.class) and use the corresponding methods there
  - See new feature notes under Tool Factory
- Caching
  - Ehcache has been removed
  - The org.moqui.context.Cache interface is replaced by javax.cache.Cache
  - Configuration options for caches changed (moqui-conf.cache-list.cache)
- NotificationMessage
  - NotificationMessage, NotificationMessageListener interfaces have various changes for more features and to better support 
    serialized messages for notification through a distributed topic
- Async Services
  - Now uses more standard java.util.concurrent interfaces
  - Removed ServiceCallAsync.maxRetry() - was never supported
  - Removed ServiceCallAsync.persist() - was never supported well, used to simply call through Quartz Scheduler when set
  - Removed persist option from XML Actions service-call.@async attribute
  - Async services never called through Quartz Scheduler (only scheduled)
  - ServiceCallAsync.callWaiter() replaced by callFuture()
  - Removed ServiceCallAsync.resultReceiver()
  - Removed ServiceResultReceiver interface - use callFuture() instead
  - Removed ServiceResultWaiter class - use callFuture() instead
  - See related new features below
- Service parameter.subtype element removed, use the much more flexible nested parameter element
- JCR and Apache Jackrabbit
  - The repository.@type, @location, and @conf-location attributes have been removed and the repository.parameter sub-element 
    added for use with the javax.jcr.RepositoryFactory interface
  - See new configuration examples in MoquiDefaultConf.xml under the repository-list element
- OWASP ESAPI and AntiSamy
  - ESAPI removed, now using simple StringEscapeUtils from commons-lang
  - AntiSamy replaced by Jsoup.clean()
- Removed ServiceSemaphore entity, now using ServiceParameterSemaphore
- Deprecated methods
  - These methods were deprecated (by methods with shorter names) long ago and with other API changes now removing them
  - Removed getLocalizedMessage() and formatValue() from L10nFacade
  - Removed renderTemplateInCurrentContext(), runScriptInCurrentContext(), evaluateCondition(), evaluateContextField(), and 
    evaluateStringExpand() from ResourceFacade
  - Removed EntityFacade.makeFind()   
- ArtifactHit and ArtifactHitBin now use same artifact type enum as ArtifactAuthz, for efficiency and consistency; configuration of
  artifact-stats by sub-type no longer supported, had little value and caused performance overhead
- Removed ArtifactAuthzRecord/Cond entities and support for them; this was never all that useful and is replaced by the 
  ArtifactAuthzFilter and EntityFilter entities
- The ContextStack class has moved to the org.moqui.util package
- Replaced Apache HttpComponents client with jetty-client to get support for HTTP/2, cleaner API, better async support, etc
- When updating to this version recommend stopping all instances in a cluster before starting any instance with the new version

### New Features

- Now using Jetty embedded for the executable WAR instead of Winstone
  - using Jetty 9 which requires Java 8
  - now internally using Servlet API 3.1.0
- Many library updates, cleanup of classes found in multiple jar files (ElasticSearch JarHell checks pass; nice in general)
- Configuration
  - Added default-property element to set Java System properties from the configuration file
  - Added Groovy string expansion to various configuration attributes
    - looks for named fields in Java System properties and environment variables
    - used in default-property.@value and all xa-properties attributes
    - replaces the old explicit check for ${moqui.runtime}, which was a simple replacement hack
    - because these are Groovy expressions the typical dots used in property names cannot be used in these strings, use an 
      underscore instead of a dot, ie ${moqui_runtime} instead of ${moqui.runtime}; if a property name contains underscores and 
      no value is found with the literal name it replaces underscores with dots and looks again
- Deployment and Docker
  - The MoquiStart class can now run from an expanded WAR file, i.e. from a directory with the contents of a Moqui executable WAR
  - On startup DataSource (database) connections are retried 5 times, every 5 seconds, for situations where init of separate 
    containers is triggered at the same time like with Docker Compose
  - Added a MySQLConf.xml file where settings can come from Java system properties or system environment variables
  - The various webapp.@http* attributes can now be set as system properties or environment variables
  - Added a Dockerfile and docker-build.sh script to build a Docker image from moqui-plus-runtime.war or moqui.war and runtime
  - Added sample Docker Compose files for moqui+mysql, and for moqui, mysql, and nginx-proxy for reverse proxy that supports 
    virtual hosts for multiple Docker containers running Moqui
  - Added script to run a Docker Compose file after copying configuration and data persistence runtime directories if needed
- Multi-Instance Management
  - New services (InstanceServices.xml) and screens in the System app for Moqui instance management
  - This replaces the removed multi-tenant functionality
  - Initially supports Docker for the instance hosting environment via Docker REST API
  - Initially supports MySQL for instance databases (one DB per instance, just like in the past)
- Tool Factory
  - Added org.moqui.context.ToolFactory interface used to initialize, destroy, and get instances of tools
  - Added tools.tool-factory element in Moqui Conf XML file; has default tools in MoquiDefaultConf.xml and can be populated or 
    modified in component and/or runtime conf XML files
  - Use new ExecutionContextFactory.getToolFactory(), ExecutionContextFactory.getTool(), and ExecutionContext.getTool() methods 
    to interact with tools
  - See non backward compatible change notes for ExecutionContextFactory
- WebSocket Support
  - Now looks for javax.websocket.server.ServerContainer in ServletContext during init, available from ECFI.getServerContainer()
  - If ServletContainer found adds endpoints defined in the webapp.endpoint element in the Moqui Conf XML file
  - Added MoquiAbstractEndpoint, extend this when implementing an Endpoint so that Moqui objects such as ExecutionContext/Factory 
    are available, UserFacade initialized from handshake (HTTP upgrade) request, etc
  - Added NotificationEndpoint which listens for NotificationMessage through ECFI and sends them over WebSocket to notify user
- NotificationMessage
  - Notifications can now be configured to send through a topic interface for distributed topics (implemented in the 
    moqui-hazelcast component); this handles the scenario where a notification is generated on one server but a user is connected 
    (by WebSocket, etc) to another
  - Various additional fields for display in the JavaScript NotificationClient including type, title and link templates, etc
- Caching
  - CacheFacade now supports separate local and distributed caches both using the javax.cache interfaces
  - Added new MCache class for faster local-only caches
    - implements the javax.cache.Cache interface
    - supports expire by create, access, update
    - supports custom expire on get
    - supports max entries, eviction done in separate thread
  - Support for distributed caches such as Hazelcast
  - New interfaces to plugin entity distributed cache invalidation through a SimpleTopic interface, supported in moqui-hazelcast
  - Set many entities to cache=never, avoid overhead of cache where read/write ratio doesn't justify it or cache could cause issues
- Async Services
  - ServiceCallAsync now using standard java.util.concurrent interfaces
  - Use callFuture() to get a Future object instead of callWaiter()
  - Can now get Runnable or Callable objects to run a service through a ExecutorService of your choice
  - Services can now be called local or distributed
    - Added ServiceCallAsync.distribute() method
    - Added distribute option to XML Actions service-call.@async attribute
    - Distributed executor is configurable, supported in moqui-hazelcast
  - Distributed services allow offloading service execution to worker nodes
- Service Jobs
  - Configure ad-hoc (explicitly executed) or scheduled jobs using the new ServiceJob and related entities
  - Tracks execution in ServiceJobRun records
  - Can send NotificationMessage, success or error, to configured topic
  - Run service job through ServiceCallJob interface, ec.service.job()
  - Replacement for Quartz Scheduler scheduled services
- Added SubEtha SMTP server which receives email messages and calls EMECA rules, an alternative to polling IMAP and POP3 servers
- Hazelcast Integration (moqui-hazelcast component)
  - These features are only enabled with this tool component in place
  - Added default Hazelcast web session replication config
  - Hazelcast can be used for distributed entity cache, web session replication, distributed execution, and OrientDB clustering
  - Implemented distributed entity cache invalidate using a Hazelcast Topic, enabled in Moqui Conf XML file with the
    @distributed-cache-invalidate attribute on the entity-facade element
- XSL-FO rendering now supports a generic ToolFactory to create a org.xml.sax.ContentHandler object, with an implementation 
  using Apache FOP now in the moqui-fop component
- JCR and Apache Jackrabbit
  - JCR support (for content:// locations in the ResourceFacade) now uses javax.jcr interfaces only, no dependencies on Jackrabbit
  - JCR repository configuration now supports other JCR implementations by using RepositoryFactory parameters
- Added ADMIN_PASSWORD permission for administrative password change (in UserServices.update#Password service)
- Added UserServices.enable#UserAccount service to enable disabled account
- Added support for error screens rendered depending on type of error
  - configured in the webapp.error-screen element in Moqui Conf XML file
  - if error screen render fails sends original error response
  - this is custom content that avoids sending an error response
- A component may now have a MoquiConf.xml file that overrides the default configuration file (MoquiDefaultConf.xml from the 
  classpath) but is overridden by the runtime configuration file; the MoquiConf.xml file in each component is merged into the main 
  conf based on the component dependency order (logged on startup)
- Added ExecutionContext.runAsync method to run a closure in a worker thread with an ExecutionContext like the current (user, etc)
- Added configuration for worker thread pool parameters, used for local async services, EC.runAsync, etc
- Transaction Facade
  - The write-through transaction cache now supports a read only mode
  - Added service.@no-tx-cache attribute which flushes and disables write through transaction cache for the rest of the transaction
  - Added flushAndDisableTransactionCache() method to flush/disable the write through cache like service.@no-tx-cache
- Entity Facade
  - In view-entity.alias.complex-alias the expression attribute is now expanded so context fields may be inserted or other Groovy 
    expressions evaluated using dollar-sign curly-brace (${}) syntax
  - Added view-entity.alias.case element with when and else sub-elements that contain complex-alias elements; these can be used for 
    CASE, CASE WHEN, etc SQL expressions
  - EntityFind.searchFormMap() now has a defaultParameters argument, used when no conditions added from the input fields Map
  - EntityDataWriter now supports export with a entity master definition name, applied only to entities exported that have a master 
    definition with the given master name
- XML Screen and Form
  - screen path URLs that don't exist are now by default disabled instead of throwing an exception
  - form-list now supports @header-dialog to put header-field widgets in a dialog instead of in the header
  - form-list now supports @select-columns to allow users to select which fields are displayed in which columns, or not displayed
  - added search-form-inputs.default-parameters element whose attributes are used as defaultParameters in searchFormMap()
  - ArtifactAuthzFailure records are only created when a user tries to use an artifact, not when simply checking to see if use is 
    permitted (such as in menus, links, etc)
  - significant macro cleanups and improvements
  - csv render macros now improved to support more screen elements, more intelligently handle links (only include anchor/text), etc
  - text render macros now use fixed width output (number of characters) along with new field attributes to specify print settings
  - added field.@aggregate attribute for use in form-list with options to aggregate field values across multiple results or
    display fields in a sub-list under a row with the common fields for the group of rows
  - added form-single.@owner-form attribute to skip HTML form element and add the HTML form attribute to fields so they are owned
    by a different form elsewhere in the web page
- The /status path now a transition instead of a screen and returns JSON with more server status information
- XML Actions now statically import all the old StupidUtilities methods so 'StupidUtilities.' is no longer needed, shouldn't be used
- StupidUtilities and StupidJavaUtilities reorganized into the new ObjectUtilities, CollectionUtilities, and StringUtilities
  classes in the moqui.util package (in the moqui-util project)

### Bug Fixes

- Fixed issues with clean shutdown running with the embedded Servlet container and with gradle test
- Fixed issue with REST and other requests using various HTTP request methods that were not handled, MoquiServlet now uses the
  HttpServlet.service() method instead of the various do*() methods
- Fixed issue with REST and other JSON request body parameters where single entry lists were unwrapped to just the entry
- Fixed NPE in EntityFind.oneMaster() when the master value isn't found, returns null with no error; fixes moqui-runtime issue #18
- Fixed ElFinder rm (moqui-runtime GitHub issue #23), response for upload
- Screen sub-content directories treated as not found so directory entries not listed (GitHub moqui-framework issue #47)
- In entity cache auto clear for list of view-entity fixed mapping of member entity fields to view entity alias, and partial match 
  when only some view entity fields are on a member entity
- Cache clear fix for view-entity list cache, fixes adding a permission on the fly
- Fixed issue with Entity/DataEdit screens in the Tools application where the parameter and form field name 'entityName' conflicted 
  with certain entities that have a field named entityName
- Concurrency Issues
  - Fixed concurrent update errors in EntityCache RA (reverse association) using Collections.synchronizedList()
  - Fixed per-entity DataFeed info rebuild to avoid multiple runs and rebuild before adding to cache in use to avoid partial data
  - Fixed attribute and child node wrapper caching in FtlNodeWrapper where in certain cases a false null would be returned

## Release 1.6.2 - 26 Mar 2016

Moqui Framework 1.6.2 is a minor new feature and bug fix release.

This release is all about performance improvements, bug fixes, library
updates and cleanups. There are a number of minor new features like better
multi-tenant handling (and security), optionally loading data on start if
the DB is empty, more flexible handling of runtime Moqui Conf XML location,
database support and transaction management, and so on.

### Non Backward Compatible Changes

- Entity field types are somewhat more strict for database operations; this
  is partly for performance reasons and partly to avoid database errors
  that happen only on certain databases (ie some allow passing a String for
  a Timestamp, others don't; now you have to use a Timestamp or other date
  object); use EntityValue.setString or similar methods to do data
  conversions higher up
- Removed the TenantCurrency, TenantLocale, TenantTimeZone, and
  TenantCountry entities; they aren't generally used and better not to have
  business settings in these restricted technical config entities

### New Features

- Many performance improvements based on profiling; cached entities finds
  around 6x faster, non cached around 3x; screen rendering also faster
- Added JDBC Connection stash by tenant, entity group, and transaction,
  can be disabled with transaction-facade.@use-connection-stash=false in
  the Moqui Conf XML file
- Many code cleanups and more CompileStatic with XML handling using new
  MNode class instead of Groovy Node; UserFacadeImpl and
  TransactionFacadeImpl much cleaner with internal classes for state
- Added tools.@empty-db-load attribute with data file types to load on
  startup (through webapp ContextListener init only) if the database is
  empty (no records for moqui.basic.Enumeration)
- If the moqui.conf property (system property, command line, or in
  MoquiInit.properties) starts with a forward slash ('/') it is now
  considered an absolute path instead of relative to the runtime directory
  allowing a conf file outside the runtime directory (an alternative
  to using ../)
- UserAccount.userId and various other ID fields changed from id-long to id
  as userId is only an internal/sequenced ID now, and for various others
  the 40 char length changed years ago is more than adequate; existing
  columns can be updated for the shorter length, but don't have to be
- Changes to run tests without example component in place (now a component
  separate from moqui-runtime), using the moqui.test and other entities
- Added run-jackrabbit option to run Apache Jackrabbit locally when Moqui
  starts and stop is when Moqui stops, with conf/etc in runtime/jackrabbit
- Added SubscreensDefault entity and supporting code to override default
  subscreens by tenant and/or condition with database records
- Now using the VERSION_2_3_23 version for FreeMarker instead of a
  previous release compatibility version
- Added methods to L10nFacade that accept a Locale when something other
  than the current user's locale is needed
- Added TransactionFacade runUseOrBegin() and runRequireNew() methods to
  run code (in a Groovy Closure) in a transaction
- ArtifactHit/Bin persistence now done in a worker thread instead of async
  service; uses new eci.runInWorkerThread() method, may be added
  ExecutionContext interface in the future
- Added XML Form text-line.depends-on element so autocomplete fields can
  get data on the client from other form fields and clear on change
- Improved encode/decode handling for URL path segments and parameters
- Service parameters with allow-html=safe are now accepted even with
  filtered elements and attributes, non-error messages are generated and
  the clean HTML from AntiSamy is used
- Now using PegDown for Markdown processing instead of Markdown4J
- Multi Tenant
  - Entity find and CrUD operations for entities in the tenantcommon group
    are restricted to the DEFAULT instance, protects REST API and so on
    regardless of admin permissions a tenant admin might assign
  - Added tenants allowed on SubscreensItem entity and subscreens-item
    element, makes more sense to filter apps by tenant than in screen
  - Improvements to tenant provisioning services, new MySQL provisioning,
    and enable/disable tenant services along with enable check on switch
  - Added ALL_TENANTS option for scheduled services, set on system
    maintenance services in quartz_data.xml by default; runs the service
    for each known tenant (by moqui.tenant.Tenant records)
- Entity Facade
  - DB meta data (create tables, etc) and primary sequenced ID queries now
    use a separate thread to run in a different transaction instead of
    suspend/resume as some databases have issues with that, especially
    nested which happens when service and framework code suspends
- Service Facade
  - Added separateThread option to sync service call as an alternative to
    requireNewTransaction which does a suspend/resume, runs service in a
    separate thread and waits for the service to complete
  - Added service.@semaphore-parameter attribute which creates a distinct
    semaphore per value of that parameter
  - Services called with a ServiceResultWaiter now get messages passed
    through from the service job in the current MessageFacade (through
    the MessageFacadeException), better handling for other Throwable
  - Async service calls now run through lighter weight worker thread pool
    if persist not set (if persist set still through Quartz Scheduler)
- Dynamic (SPA) browser features
  - Added screen element when render screen to support macros at the screen
    level, such as code for components and services in Angular 2
  - Added support for render mode extension (like .html, .js, etc) to
    last screen name in screen path (or URL), uses the specified
    render-mode and doesn't try to render additional subscreens
  - Added automatic actions.json transition for all screens, runs actions
    and returns results as JSON for use in client-side template rendering
  - Added support for .json extension to transitions, will run the
    transition and if the response goes to another screen returns path to
    that screen in a list and parameters for it, along with
    messages/errors/etc for client side routing between screens

### Bug Fixes

- DB operations for sequenced IDs, service semaphores, and DB meta data are
  now run in a separate thread instead of tx suspend/resume as some
  databases have issues with suspend/resume, especially multiple
  outstanding suspended transactions
- Fixed issue with conditional default subscreen URL caching
- Internal login from login/api key and async/scheduled services now checks
  for disabled accounts, expired passwords, etc just like normal login
- Fixed issue with entity lists in TransactionCache, were not cloned so
  new/updated records changed lists that calling code might use
- Fixed issue with cached entity lists not getting cleared when a record is
  updated that wasn't in a list already in the cache but that matches its
  condition
- Fixed issue with cached view-entity lists not getting cleared on new or
  updated records; fixes issues with new authz, tarpits and much more not
  applied immediately
- Fixed issue with cached view-entity one results not getting cleared when
  a member entity is updated (was never implemented)
- Entities in the tenantcommon group no longer available for find and CrUD
  operations outside the DEFAULT instance (protect tenant data)
- Fixed issue with find one when using a Map as a condition that may
  contain non-PK fields and having an artifact authz filter applied, was
  getting non-PK fields and constraining query when it shouldn't
  (inconsistent with previous behavior)
- Fixed ElasticSearch automatic mappings where sub-object mappings always
  had just the first property
- Fixed issues with Entity DataFeed where cached DataDocument mappings per
  entity were not consistent and no feed was done for creates
- Fixed safe HTML service parameters (allow-html=safe), was issue loading
  antisamy-esapi.xml though ESAPI so now using AntiSamy directly
- Fixed issues with DbResource reference move and other operations
- Fixed issues with ResourceReference operations and wiki page updates


## Release 1.6.1 - 24 Jan 2016

Moqui Framework 1.6.1 is a minor new feature and bug fix release.

This is the first release after the repository reorganization in Moqui 
Ecosystem. The runtime directory is now in a separate repository. The 
framework build now gets JAR files from Bintray JCenter instead of having
them in the framework/lib directory. Overall the result is a small
foundation with additional libraries, components, etc added as needed using
Gradle tasks.

### Build Changes

- Gradle tasks to help handle runtime directory in a separate repository
  from Moqui Framework
- Added component management features as Gradle tasks
  - Components available configured in addons.xml
  - Repositories components come from configured in addons.xml
  - Get component from current or release archive (getCurrent, getRelease)
  - Get component from git repositories (getGit)
  - When getting a component, automatically gets all components it depends
    on (must be configured in addons.xml so it knows where to get them)
  - Do a git pull for moqui, runtime, and all components
- Most JAR files removed, framework build now uses Bintray JCenter
- JAR files are downloaded as needed on build
- For convenience in IDEs to copy JAR files to the framework/dependencies
  directory use: gradle framework:copyDependencies; note that this is not
  necessary in IntelliJ IDEA (will import dependencies when creating a new
  project based on the gradle files, use the refresh button in the Gradle
  tool window to update after updating moqui)
- If your component builds source or runs Spock tests changes will be
  needed, see the runtime/base-component/example/build.gradle file

### New Features

- The makeCondition(Map) methods now support _comp entry for comparison
  operator, _join entry for join operator, and _list entry for a list of
  conditions that will be combined with other fields/values in the Map
- In FieldValueCondition if the value is a collection and operator is
  EQUALS set to IN, or if NOT_EQUAL then NOT_IN

### Bug Fixes

- Fixed issue with EntityFindBase.condition() where condition break down
  set ignore case to true
- Fixed issue with from/thru date where conversion from String was ignored
- Fixed MySQL date-time type for milliseconds; improved example conf for XA
- If there are errors in screen actions the error message is displayed
  instead of rendering the widgets (usually just resulting in more errors)


## Long Term To Do List - aka Informal Road Map

- Support local printers, scales, etc in web-based apps using https://qz.io/

- PDF, Office, etc document indexing for wiki attachments (using Apache Tika)
- Wiki page version history with full content history diff, etc; store just differences, lib for that?
  - https://code.google.com/archive/p/java-diff-utils/
    - compile group: 'com.googlecode.java-diff-utils', name: 'diffutils', version: '1.3.0'
  - https://bitbucket.org/cowwoc/google-diff-match-patch/
    - compile group: 'org.bitbucket.cowwoc', name: 'diff-match-patch', version: '1.1'

- Option for transition to only mount if all response URLs for screen paths exist

- Saved form-list Finds
  - Save settings for a user or group to share (i.e. associate with userId or userGroupId). Allow for any group a user is in.
  - allow different aggregate/show-total/etc options in select-columns, more complex but makes sense?
  - add form-list presets in xml file, like saved finds but perhaps more options? allow different aggregate settings in presets?

- form-list data prep, more self-contained
  - X form-list.entity-find element support instead of form-list.@list attribute
  - _ form-list.service-call
  - _ also more general form-list.actions element?
- form-single.entity-find-one element support, maybe form-single.actions too

- Instance Provisioning and Management
  - embedded and gradle docker client (for docker host or docker swarm)
    - direct through Docker API
      - https://docs.docker.com/engine/reference/commandline/dockerd/#bind-docker-to-another-host-port-or-a-unix-socket
      - https://docs.docker.com/engine/security/https/
      - https://docs.docker.com/engine/reference/api/docker_remote_api/

- Support incremental (add/subtract) updates in EntityValue.update() or a variation of it; deterministic DB style
- Support seek for faster pagination like jOOQ: https://blog.jooq.org/2013/10/26/faster-sql-paging-with-jooq-using-the-seek-method/

- Improved Distributed Datasource Support
  - Put all framework, mantle entities in the 4 new groups: transactional, nontransactional, configuration, analytical
  - Review warnings about view-entities that have members in multiple groups (which may be in different databases)
  - Test with transactional in H2 and nontransactional, configuration, analytical in OrientDB
  - Known changes needed
    - Check distributed foreign keys in create, update, delete (make sure records exist or don't exist in other databases)
    - Add augment-member to view-entity that can be in a separate database
      - Make it easier to define view-entity so that caller can treat it mostly as a normal join-based view
      - Augment query results with optionally cached values from records in a separate database
      - For conditions on fields from augment-member do a pre-query to get set of PKs, use them in an IN condition on
        the main query (only support simple AND scenario, error otherwise); sort of like a sub-select
      - How to handle order by fields on augment-member? Might require separate query and some sort of fancy sorting...
    - Some sort of EntityDynamicView handling without joins possible? Maybe augment member methods?
    - DataDocument support across multiple databases, doing something other than one big dynamic join...
  - Possibly useful
    - Consider meta-data management features such as versioning and more complete history for nontransactional and
      configuration, preferably using some sort of more efficient underlying features in the datasource
      (like Jackrabbit/Oak; any support for this in OrientDB? ElasticSearch keeps version number for concurrency, but no history)
    - Write EntityFacade interface for ElasticSearch to use like OrientDB?
    - Support persistence through EntityFacade as nested documents, ie specify that detail/etc entities be included in parent/master document
    - SimpleFind interface as an alternative to EntityFind for datasources that don't support joins, etc (like OrientDB)
      and maybe add support for the internal record ID that can be used for faster graph traversal, etc

- Try Caffeine JCache at https://github.com/ben-manes/caffeine
  - do in moqui-caffeine tool component
  - add multiple threads to SpeedTest.xml?

- WebSocket Notifications
  - Increment message, event, task count labels in header?
    - DataDocument add flag if new or updated
    - if new increment count with JS
    - Side note: DataDocument add info about what was updated somehow?
- User Notification
  - Add Moqui Conf XML elements to configure NotificationMessageListener classes
  - Listener to send Email with XML Screen to layout (and try out using JSON documents as nested Maps from a screen)
    - where to configure the email and screen to use? use EmailTemplate/emailTemplateId, but where to specify?
      - for notifications from DataFeeds can add DataFeed.emailTemplateId (or not, what about toAddresses, etc?)
      - maybe have a more general way to configure details of topics, including emailTemplateId and screenLocation...

- Hazelcast based improvements
  - configuration for 'microservice' deployments, partitioning services to run on particular servers in a cluster and
    not others (partition groups or other partition feature?)
  - can use for reliable WAN service calls like needed for EntitySync?
    - ie to a remote cluster
    - different from commercial only WAN replication feature
    - would be nice for reliable message queue
  - Quartz Scheduler
    - can use Hazelcast for scheduled service execution in a cluster, perhaps something on top of, underneath, or instead of Quartz Scheduler?
    - consider using Hazelcast as a Quartz JobStore, ie: https://github.com/FlavioF/quartz-scheduler-hazelcast-jobstore
  - DB (or ElasticSearch?) MapStore for persisted (backed up) Hazelcast maps
    - use MapStore and MapLoader interfaces
    - see http://docs.hazelcast.org/docs/latest/manual/html-single/index.html#loading-and-storing-persistent-data
    - https://github.com/mozilla-metrics/bagheera-elasticsearch
      - older, useful only as a reference for implementing something like this in Moqui
    - best to implement something using the EntityFacade for easier configuration, etc
    - see JDBC, etc samples: https://github.com/hazelcast/hazelcast-code-samples/tree/master/distributed-map/mapstore/src/main/java
  - Persisted Queue for Async Services, etc
    - use QueueStore interface
    - see http://docs.hazelcast.org/docs/latest/manual/html-single/index.html#queueing-with-persistent-datastore
    - use DB?

- XML Screens
  - Screen section-iterate pagination
  - Screen form automatic client JS validation for more service in-parameters
    for: number-range, text-length, text-letters, time-range, credit-card.@types
  - Dynamic Screens (database-driven: DynamicScreen* entities)
- Entity Facade
  - LiquiBase integration (entity.change-set element?)
  - Add view log, like current change audit log (AuditLogView?)
  - Improve entity cache auto-clear performance using ehcache search
    http://ehcache.org/generated/2.9.0/html/ehc-all/#page/Ehcache_Documentation_Set%2Fto-srch_searching_a_cache.html%23
- Artifact Execution Facade
  - Call ArtifactExecutionFacade.push() (to track, check authz, etc) for
    other types of artifacts (if/as determined to be helpful), including:
    Component, Webapp, Screen Section, Screen Form, Screen Form Field,
    Template, Script, Entity Field
  - For record-level authz automatically add constraints to queries if
    the query follows an adequate pattern and authz requires it, or fail
    authz if can't add constraint
- Tools Screens
  - Auto Screen
    - Editable data grid, created by form-list, for detail and assoc related entities
  - Entity
    - Entity model internal check (relationship, view-link.key-map, ?)
    - Database meta-data check/report against entity definitions; NOTE: use LiquiBase for this
  - Script Run (or groovy shell?)
  - Service
    - Configure and run chain of services (dynamic wizard)
  - Artifact Info screens (with in/out references for all)
    - Screen tree and graph browse screen
    - Entity usage/reference section
    - Service usage/reference section on ServiceDetail screen
  - Screen to install a component (upload and register, load data from it; require special permission for this, not enabled on the demo server)

- Data Document and Feed
  - API (or service?) push outstanding data changes (registration/connection, time trigger; tie to SystemMessage)
  - API (or service?) receive/persist data change messages - going reverse of generation for DataDocuments... should be interesting
  - Consumer System Registry
    - feed transport (for each: supports confirmation?)
      - WebSocket (use Notification system, based on notificationName (and userId?))
  - Service to send email from DataFeed (ie receive#DataFeed implementation), use XML Screen for email content
    - don't do this directly, do through NotificationMessage, ie the next item... or maybe not, too many parameters for
      email from too many places related to a DataDocument, may not be flexible enough and may be quite messy
  - Service (receive#DataFeed impl) to send documents as User NotificationMessages (one message per DataDocument); this
    is probably the best way to tie a feed to WebSocket notifications for data updates
    - Use the dataFeedId as the NotificationMessage topic
    - Use this in HiveMind to send notifications of project, task, and wiki changes (maybe?)

- Integration
  - OData V4 (http://www.odata.org) compliant entity auto REST API
    - like current but use OData URL structure, query parameters, etc
    - mount on /odata4 as alternative to existing /rest
    - generate EDMX for all entities (and exported services?)
    - use Apache Olingo (http://olingo.apache.org)
    - see: https://templth.wordpress.com/2015/04/27/implementing-an-odata-service-with-olingo/
    - also add an ElasticSearch interface? https://templth.wordpress.com/2015/04/03/handling-odata-queries-with-elasticsearch/
  - Generate minimal Data Document based on changes (per TX possible, runs async so not really; from existing doc, like current ES doc)
  - Update database from Data Document
  - Data Document UI
    - show/edit field, rel alias, condition, link
    - special form for add (edit?) field with 5 drop-downs for relationships, one for field, all updated based on
      master entity and previous selections
  - Data Document REST interface
    - get single by dataDocumentId and PK values for primary entity
    - search through ElasticSearch for those with associated feed/index
    - json-schema, RAML, Swagger API defs
    - generic service for sending Data Document to REST (or other?) end point
  - Service REST API
    - allow mapping DataDocument operations as well
    - Add attribute for resource/method like screen for anonymous and no authz access
  - OAuth2 Support
    - Simple OAuth2 for authentication only
      - https://tools.ietf.org/html/draft-ietf-oauth-v2-27#section-4.4
      - use current api key functionality, or expand for limiting tokens to a particular client by registered client ID
    - Use Apache Oltu, see https://cwiki.apache.org/confluence/display/OLTU/OAuth+2.0+Authorization+Server
    - Spec at http://tools.ietf.org/html/rfc6749
    - http://oltu.apache.org/apidocs/oauth2/reference/org/apache/oltu/oauth2/as/request/package-summary.html
    - http://search.maven.org/#search|ga|1|org.apache.oltu
    - https://stormpath.com/blog/build-api-restify-stormpath/
    - https://github.com/PROCERGS/login-cidadao/blob/master/app/Resources/doc/en/examplejava.md
    - https://github.com/swagger-api/swagger-ui/issues/807
    - Add authz and token transitions in rest.xml
    - Support in Service REST API (and entity/master?)
    - Add examples of auth and service calls using OAuth2
    - Add OAuth2 details in Swagger and RAML files
    - More?

- AS2 Client and Server
  - use OpenAS2 (http://openas2.sourceforge.net, https://github.com/OpenAS2/OpenAs2App)?
  - tie into SystemMessage for send/receive (with AS2 service for send, code to receive SystemMessage from AS2 server)

- Email verification by random code on registration and email change
- Login through Google, Facebook, etc
  - OpenID, SAML, OAuth, ...
  - https://developers.facebook.com/docs/facebook-login/login-flow-for-web/v2.0

- Workflow that manages activity flow with screens and services attached to
  activities, and tasks based on them taking users to defined or automatic
  screen; see BonitaSoft.com Open Source BPM for similar concept; generally
  workflow without requiring implementation of an entire app once the
  workflow itself is defined
