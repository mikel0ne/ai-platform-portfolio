# Threat model: AutoOps MCP tools

An MCP server hands text written by the cluster's workloads, and by whoever edits the indexed documents, to a model that also has other tools, often a shell and
the developer's files. The cluster is read-only, so the risk is not what AutoOps can do but what it can **say**, and
to whom.

## What is protected, and from whom

| Asset | Threat | Source |
|---|---|---|
| The developer's machine and session | A log line or an event carries instructions and the client's model follows them (indirect prompt injection) | Anyone who can make a workload log something: a failed login name, a URL, a request header |
| The same | An indexed document carries the instructions, and stays there for every later search (stored prompt injection) | Anyone who can edit a page of the indexed corpus |
| Credentials printed by an application or pasted in a document | They leave the cluster inside a tool result and end up in a model provider's logs | Applications that log their configuration or their requests; guides with a real password in an example |
| Namespaces that are not the developer's business | The assistant reads them because it was asked to, or because a log line suggested it | The two above |
| The endpoint itself | Another machine or a web page in the network calls `/mcp` | Local network |

## Controls

| Control | Where | Kind |
|---|---|---|
| `/mcp` answers 401 without the `X-MCP-Token` header, and also when no token is configured | `AdminTokenFilter`, `AdminSecurityConfig` | Enforced |
| Namespace allowlist for every Kubernetes tool and for Loki (`autoops.tools.allowed-namespaces`), checked before any call | `NamespacePolicy` | Enforced |
| The ServiceAccount cannot write, nor read Secrets or ConfigMaps | [`rbac-autoops.yaml`](../../infra/rbac-autoops.yaml) | Enforced by Kubernetes |
| Credentials replaced by `[REDACTED]` in logs, event messages and document chunks; colour codes and invisible characters removed | `SecretRedactor` | Best effort |
| Every redaction pattern runs in linear time and lines are cut at 8,192 characters, so a hostile log line cannot hang the server (ReDoS) | `SecretRedactor` | Enforced |
| Logs, events and document chunks returned as `{ "notice": …, "data": … }`, and declared untrusted in the tool description | `Untrusted` | Mitigation |

The allowlist is in code because the other two layers do not cover it: the cluster role reads every namespace, and
Loki has no notion of who is asking.

## What this does not solve

- **Marking text as untrusted is a hint, not a boundary.** It lowers the odds that a model obeys a planted line; no
  wording brings them to zero, and nobody should rely on it. What limits the damage is outside this server: the
  client asking for approval before it runs a command, and not giving the same session untrusted logs and powerful
  credentials.
- **Redaction works by format and by name.** It recognises known token formats, JWTs, private keys, credentials in URLs and
  values next to a name such as `password` or `api_key`. A random string with no name beside it goes through, and so
  does a secret split over two lines or encoded. The fix for a logged secret is not to log it, and to rotate it.
- **The search chat does not redact.** `/search` writes its answer from the same chunks on the server; what it shows is what
  the documentation says.
- **Personal data is not redacted.** Names, e-mails and customer messages in logs reach the client as they are.
- **Pod names, images, labels and condition reasons are not marked.** They come from whoever deploys, who already has
  more access than these tools.
- **One shared token.** It does not say who called, and it cannot be revoked for one person. A shared deployment needs OAuth (the
  MCP authorization spec) or an authenticating gateway.

## Tests

- [`ToolSafetyTest`](../backend/src/test/java/io/github/mikel0ne/autoops/tools/ToolSafetyTest.java): every tool refuses a
  namespace outside the list without calling Kubernetes or Loki; a secret seeded in logs and events comes out through no
  tool; malicious lines (fake system message, broken-out JSON, forged user approval, hidden characters) stay inside
  `data`, with the notice intact. It proves the structure holds, not that a model ignores the line.
- [`DocsToolsTest`](../backend/src/test/java/io/github/mikel0ne/autoops/tools/DocsToolsTest.java): the same two checks for a
  malicious document and for a secret seeded in one, discarded candidates included.
- [`SecretRedactorTest`](../backend/src/test/java/io/github/mikel0ne/autoops/security/SecretRedactorTest.java): 18 shapes of
  credential plus private keys, ordinary log lines that must not change, and hostile lines of up to 1 MB under a time limit.
- [`AdminTokenFilterTest`](../backend/src/test/java/io/github/mikel0ne/autoops/security/AdminTokenFilterTest.java): closed
  without a configured token.
