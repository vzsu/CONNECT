# Local API and CLI

**Satisfies:** FR-10.2, FR-10.3, FR-10.5
**Phase:** 1 (basic), 4 (complete)
**Lives in:** `daemon/` and `cli/`

The dev-nerd layer. This is what makes CONNECT yours rather than a closed appliance, and it is what lets an external agent drive the whole fleet.

---

## Why this is more important than it looks

Three separate payoffs from one piece of work:

1. **The UI is forced to be honest.** Island and Android app are clients of this API, same as everything else. If the API cannot express something, the UI cannot do it, which means headless mode never silently rots.
2. **Automation is free.** The rules engine (`fleet-handoff-rules.md`) is just an API client.
3. **External agents can drive it.** Any script, in any language, can run the fleet — with a token, over loopback, with no sandbox risk because it is a separate process.

---

## Binding

- **Loopback only.** `127.0.0.1`, default port 47600. Never binds to `0.0.0.0`. ⚠️ Binding to all interfaces would expose an unauthenticated-adjacent control surface to the LAN — exactly the thing the capability model exists to prevent.
- **Auth:** a random 32-byte token written at startup to `~/.connect/api.token` with user-only permissions (`0600`, or the Windows ACL equivalent). Clients read the file and send `Authorization: Bearer <token>`.

> **Why a token file rather than no auth on loopback:** any process on the machine can reach loopback, including a browser tab executing JavaScript against `localhost`. A token in a user-only file means only processes running as you can use the API.

---

## REST surface

```
GET    /v1/state                      full snapshot — devices, transfers, caps, health
GET    /v1/health                     daemon liveness, plugin health

GET    /v1/devices                    paired + discovered
GET    /v1/devices/{id}
POST   /v1/devices/pair               { address } → returns SAS to confirm
POST   /v1/devices/{id}/confirm       { sas }
DELETE /v1/devices/{id}               unpair
POST   /v1/devices/{id}/ring

GET    /v1/caps                       the full matrix
PUT    /v1/caps/{subject}/{object}/{cap}   { mode, expiresAt }
DELETE /v1/caps/{subject}/{object}/{cap}
POST   /v1/caps/panic                 revoke everything, rotate admin key

GET    /v1/transfers
POST   /v1/transfers                  { path, to } → transferId
POST   /v1/transfers/{id}/pause|resume|cancel

GET    /v1/clipboard                  current
PUT    /v1/clipboard                  set, optionally broadcast
GET    /v1/clipboard/history?limit=50

POST   /v1/input/cross                { device }  move the cursor there now
GET    /v1/input/layout
PUT    /v1/input/layout

GET    /v1/plugins
POST   /v1/plugins/{id}/restart

GET    /v1/stats/latency?peer={id}    per-stage table from latency-budget.md
GET    /v1/stats/transport

GET    /v1/audit?since=&limit=
```

**Conventions:** JSON. Errors as RFC 7807 problem details. Every mutating endpoint is idempotent where it can be, and takes an optional `Idempotency-Key`.

---

## WebSocket event stream

```
GET /v1/events          upgrade; optional ?topics=files.*,input.*
```

Every `ctx.events.emit()` from every plugin arrives here.

```json
{ "topic": "files.progress", "ts": 1764300000123456,
  "data": { "transferId": "01JD...", "bytes": 5242880, "total": 104857600, "rate": 12582912 } }
```

**Rules:**
- Topic filtering is server-side with glob patterns — the Island subscribing to everything and filtering client-side wastes the bandwidth it is trying to save.
- Rate-limited per topic; `files.progress` is capped at 4/sec/transfer at the source.
- On connect, the client should `GET /v1/state` once then follow events. Snapshot plus stream, never polling.

---

## CLI

```bash
connect status                          # fleet at a glance
connect devices                         # list
connect pair 192.168.1.42               # prints SAS, waits for confirm
connect send report.pdf --to pixel      # with a progress bar
connect send *.jpg --to tablet --queue  # queued, returns immediately
connect pull pixel:DCIM/Camera ./photos
connect clip                            # print current clipboard
connect clip --set "text" --to all
connect clip history --limit 20
connect cross tablet                    # jump the cursor there
connect caps                            # the matrix, as a table
connect caps grant pixel clip.read --mode persistent
connect caps revoke pixel clip.read
connect caps panic --confirm
connect latency --peer pixel --duration 60s
connect ring pixel
connect watch files.*                   # tail the event stream
connect rules --list | --dry-run
connect daemon start|stop|status
```

### CLI design rules

| Rule | Why |
|---|---|
| Device names accept unambiguous prefixes (`pixel` → `pixel-9b1cd4f2a0`) | Nobody types a fingerprint |
| `--json` on every read command | Scriptable output; human-readable by default |
| Exit codes mean something: 0 ok, 1 error, 2 bad usage, 3 daemon unreachable, 4 permission denied | Shell scripts branch on these |
| Progress bars to stderr, data to stdout | `connect send x --json \| jq` works while still showing progress |
| Destructive commands require `--confirm` | `caps panic`, `devices delete` |
| `connect <noun> <verb>` consistently | Guessable |

> **The `--json` and exit-code rules are what make this agent-usable.** An agent calling `connect send` needs a machine-readable result and a meaningful exit code, not prose. Design for that reader from the start; it costs nothing and retrofitting is miserable.

---

## Driving it from an agent

The intended pattern, worth writing down because it is a goal of the project:

```bash
# An external orchestrator can do anything the Island can.
connect status --json | jq '.devices[] | select(.batteryPct < 20)'
connect send ./build/app.apk --to pixel --json
connect watch 'files.complete' --json | while read -r ev; do
    handle "$ev"
done
```

Nothing special is required — the agent is just another API client with the token. No plugin, no sandbox, no elevated access.

---

## Failure modes

| What goes wrong | Behaviour |
|---|---|
| Daemon not running | CLI exits 3 with "daemon not running — `connect daemon start`" |
| Token file missing/unreadable | Exit 4 with the expected path |
| Port 47600 in use | Daemon tries 47601–47610, writes the chosen port next to the token file; CLI reads it |
| WebSocket client is slow | Bounded per-client buffer; on overflow, drop the client with a `slow_consumer` close code rather than growing memory |
| Request for a device that does not exist | 404 with the list of known device names |
| Ambiguous device prefix | Exit 2, listing the matches |

The slow-consumer rule matters: an unbounded per-client queue is how a daemon runs out of memory because someone left a `connect watch` in a suspended terminal.

---

## OpenAPI

The daemon serves its own spec at `/v1/openapi.json`, generated from the route definitions.

Generated, not hand-written. A hand-written spec drifts from the implementation within two weeks and then actively misleads.

---

## Testing

| Test | Type | Pass condition |
|---|---|---|
| Loopback binding only | security | `netstat` shows 127.0.0.1 only; a request from another LAN host is refused |
| Token required | security | Request without a token → 401 |
| Token file permissions | security | 0600 / user-only ACL verified |
| Port fallback | integration | With 47600 occupied, daemon starts on 47601 and the CLI finds it |
| Event stream completeness | integration | Every plugin event reaches a subscribed client |
| Topic filtering is server-side | integration | A client subscribed to `files.*` receives no `input.*` |
| Slow consumer | chaos | Client dropped; daemon memory stays flat |
| CLI exit codes | unit | All six codes produced in the right circumstances |
| `--json` on every read command | unit | Enumerate and assert |
| OpenAPI matches routes | unit | Generated spec covers every registered route |
| **UI uses only the API** | architecture | A build check confirms no UI module depends on `core`/`daemon`/plugins |

---

## Agent instructions

**Task:** implement the local API in `daemon/` (Ktor) and the CLI in `cli/`.

**Acceptance criteria:**
- [ ] All eleven tests pass.
- [ ] Every endpoint listed above exists and is covered by the generated OpenAPI spec.
- [ ] The Island and the Android app are proven to use only this API — the architecture check passes.
- [ ] `connect send` shows a progress bar on stderr while emitting JSON on stdout, and piping to `jq` works.
- [ ] A worked agent-driving example from the section above runs successfully and is included in the report.
- [ ] Slow-consumer handling verified with a client that stops reading.

**Do not:**
- Bind to anything but loopback.
- Skip the token because "it's only localhost".
- Hand-write the OpenAPI spec.
- Let the UI bypass the API.
- Let any WebSocket client buffer grow without bound.
