# quarkus-chat-ui

quarkus-chat-ui is a web UI in which several LLM conversations work together, and in which every
request, reply and tool call is written to a log database. It is a Quarkus application: one uber-jar,
run on your own computer or a server, talking to OpenAI-compatible LLM servers and, through plugins,
to CLI harnesses such as Claude Code and Codex.

The repository also holds agent-connector-kernel, the part of quarkus-chat-ui that has no screen and
no log, and ssh-connector, an application built on it that lets a confined harness use a remote
cluster over ssh.

## Modules

| Module | Artifact | What it is |
|---|---|---|
| `plugin-api` | `quarkus-chat-ui-plugin-api` | The interfaces the body and the plugin jars share: providers, provider factories and conversation tools |
| `agent-connector-kernel` | `agent-connector-kernel` | The headless part: the plain tools and the tool runner, the MCP server, the LLM proxy, the Podman launchers for harnesses, and the plugin registry |
| `app` | `quarkus-chat-ui` | The body: conversations and their agent loop, the I/O log, the web UI and the `openai-compat` provider |
| `plugin-web-tools` | `quarkus-chat-ui-plugin-web-tools` | `web_search`, `fetch` and `scholar_search` |
| `plugin-shell` | `quarkus-chat-ui-plugin-shell` | A `bash` tool |
| `plugin-harness` | `quarkus-chat-ui-plugin-harness` | Claude Code and Codex as providers |
| `ssh-tools` | `ssh-tools` | Seven ssh tools (`run_command`, `submit_job`, `job_status`, `cancel_job`, `list_remote`, `upload_file`, `download_file`) that run OpenSSH with a fixed argument array |
| `ssh-connector` | `ssh-connector` | A Quarkus application that serves the ssh tools and the LLM proxy on one owner-only Unix socket and starts one harness in a rootless Podman container |

The group id is `com.scivicslab.chatui`. The `e2e` directory holds end-to-end check programs that
run outside the Maven build.

## Build

Java 25 (GraalVM CE) and Maven:

```
rm -rf target */target
mvn install
```

This produces `app/target/quarkus-chat-ui-4.0.0-SNAPSHOT.jar`, the plugin jars under
`plugin-*/target/`, and `ssh-connector/target/ssh-connector-4.0.0-SNAPSHOT.jar`.

## Run

Almost every option can stay at its default, so there are two ways to start.

**From the command line alone.** Write only what differs from the defaults; usually that is the URL of
the LLM server:

```
java -Dchat-ui.servers=http://localhost:8000 -jar app/target/quarkus-chat-ui-4.0.0-SNAPSHOT.jar
```

**From one YAML file**, when there is more to write. `chat-ui.config` names the file:

```
java -Dchat-ui.config=chat-ui.yaml -jar app/target/quarkus-chat-ui-4.0.0-SNAPSHOT.jar
```

```yaml
quarkus:
  http:
    port: 28030

chat-ui:
  servers:
    - http://localhost:8000
  default-model: google/gemma-4-26B-A4B-it
  plugins:
    - quarkus-chat-ui-plugin-web-tools.jar
    - quarkus-chat-ui-plugin-harness.jar
  panels:
    - log-search=quarkus-chat-ui-panel-log-search.jar
  harness:
    claude-model: sonnet
```

Then open `http://localhost:28030/`.

An option written in several places takes the value of the last of: its default, the YAML file, the
environment variable (`CHAT_UI_SERVERS` for `chat-ui.servers`), the command line (`-Dname=value`). So
several instances can share one file and differ on the command line. An option with several values
(comma-separated, or a YAML list) is replaced as a whole. A relative path is taken from the directory the
process is started in.

A YAML file that is missing or cannot be read, and a `chat-ui.` name that is not listed below, stop the
start with a message. At start-up the log shows each option that differs from its default, and where it was
written.

### Options

What depends on your environment:

| option | what it decides | default |
|---|---|---|
| `quarkus.http.port` | the port the Web UI is opened at | `28030` |
| `chat-ui.servers` | URLs of the OpenAI-compatible LLM servers (several allowed) | `http://localhost:8000` |
| `chat-ui.default-model` | the model a new conversation with a local LLM starts with | the first model the server lists |
| `chat-ui.plugins` | plugin jars to load (several allowed); an instance started without one has none of its code | none |
| `chat-ui.panels` | jars of right-pane screens, as `name=path` (several allowed) | none |
| `chat-ui.comfyui.url` | URL of the ComfyUI that makes a Workflow's images, when `chat-ui.plugins` lists `quarkus-chat-ui-plugin-comfyui.jar` | none: no images are made |

Preferences and places of files:

| option | what it decides | default |
|---|---|---|
| `chat-ui.keybind` | keys of the prompt box: `emacs`, or `default` for the browser's own | `emacs` |
| `chat-ui.write-root` | the directory a conversation may write in, where its shell commands run too | the directory the process is started in |
| `chat-ui.read-roots` | directories a conversation may read, besides `chat-ui.write-root` (several allowed) | none |
| `chat-ui.skill-roots` | directories of the skills offered to the LLM (several allowed) | `~/.claude/skills` |
| `chat-ui.images.dir` | where a Workflow's images and their graph templates are kept | `chat-ui-images` in the directory the process is started in |
| `chat-ui.iolog.db-path` | path of the H2 database that records the conversations; `-<port>` is appended | `chat-ui-iolog` |
| `chat-ui.docsearch.url` | URL of the html-saurus that searches your documents | `http://localhost:28001` |
| `chat-ui.openalex.mailto` | mail address told to OpenAlex with each search for papers | none |
| `chat-ui.workflow-plugins` | Turing Workflow plugins a workflow may load, as Maven coordinates or jar paths (several allowed) | none |
| `chat-ui.external-proxy.upstream-base-url` | the LLM server that calls from other programs are relayed to, and recorded | none: nothing is relayed |

Claude Code and Codex, when `chat-ui.plugins` lists `quarkus-chat-ui-plugin-harness.jar`:

| option | what it decides | default |
|---|---|---|
| `chat-ui.harness.claude-model` | the model a new conversation with Claude Code starts with | `sonnet` |
| `chat-ui.harness.codex-model` | the model a new conversation with Codex starts with | the model Codex chooses |
| `chat-ui.harness.codex-sandbox` | what the commands Codex runs may touch: `danger-full-access`, everything; `workspace-write`, writing only in the working directory and no network; `read-only` | `danger-full-access` |
| `chat-ui.harness.permission-mode` | Claude Code's permission mode | `bypassPermissions` |
| `chat-ui.harness.session-dir` | where the files that resume a conversation after a restart are kept | `~/.chat-ui-with-audit-trail/harness-sessions` |
| `chat-ui.harness.claude-projects-dir` | where Claude Code keeps its own transcripts | `~/.claude/projects` |

Limits of time and amount:

| option | what it decides | default |
|---|---|---|
| `chat-ui.max-reply-tokens` | most tokens in one reply of a local LLM | `65536` |
| `chat-ui.max-observation-chars` | most characters a workflow keeps of one tool result | `20000` |
| `chat-ui.window-limits` | context window of models whose server does not report it, as `part-of-name=tokens` (several allowed); added to the built-in table | none added |
| `chat-ui.timekeeper.urgent-wait-minutes` | how long an urgent request waits for the running reply | `10` |
| `chat-ui.timekeeper.child-reply-warn-minutes` | after how long a conversation is told that a reply it asked for has not come | `10` |
| `chat-ui.suggest-prompt.update-interval-minutes` | how often Suggest prompt updates its summary of the work | `10` |
| `chat-ui.iolog.compress` | whether the recorded conversations are compressed | `true` |
| `chat-ui.reminder-decision` | whether a promise to report later is noticed and followed up | `true` |

Other instances:

| option | what it decides | default |
|---|---|---|
| `chat-ui.workspace-url` | URL of the quarkus-AI-workspace that knows the running instances. Its Settings' translation model does the helpers' work of every project whose Helper model is Auto | none: not connected |
| `chat-ui.peers` | instances to connect to without it, as `name=host:port` or a URL (several allowed) | none |
| `chat-ui.node-name` | the name other instances know this one by | `chat-ui-<port>` |
| `chat-ui.actor-port` | the port other instances reach this one at | the port plus 1000 |

For tests only:

| option | what it decides | default |
|---|---|---|
| `chat-ui.mcp.key-secret` | the secret the conversations' MCP keys are derived from | random at each start |

API keys are not options: pass them in the environment variables `LLM_API_KEY`, `ANTHROPIC_API_KEY` and
`OPENAI_API_KEY`.

## Voice input

Beside the message box there is a microphone button when one of `chat-ui.servers` is a
[quarkus-gpu-broker](https://github.com/scivicslab/quarkus-gpu-broker) that lists the queue `dictation-whisper`. Press it,
speak, and press it again: what you said is put into the message box, where you can correct it before you send it. One
recording is up to two minutes long.

Browsers allow the microphone only on `localhost` and over HTTPS, so open the screen at `http://localhost:<port>` or behind
an HTTPS proxy.

## Screens that can be replaced while it runs

A screen of the right pane can live in a jar of its own. `chat-ui.panels` lists them as
`<name>=<path of the jar>`, separated by commas:

```
-Dchat-ui.panels=log-search=panel-log-search/target/quarkus-chat-ui-panel-log-search-4.0.0-SNAPSHOT.jar
```

Each is an entry of the right pane's menu. After the jar was built again, its **Reload** button (or
`POST /api/panels/<name>/reload`) shows the new version; the process, and every conversation in it, goes
on. When the new jar cannot be read, or its `describe` or `page` does not succeed, the reason is shown and
the version in use stays.

The jar's manifest names a class in `Panel-Actor`. It implements `CallableByActionName`, has a
constructor without arguments, and answers three actions:

| action | argument | answer |
|---|---|---|
| `describe` | | `{"title": ..., "description": ...}`, for the menu |
| `page` | | the HTML page, shown in a frame at `/api/panels/<name>/page` |
| `query` | `{"jdbcUrl": ..., "params": {...}}` | JSON, for the page's own `fetch("query?...")` |

`jdbcUrl` opens the I/O log database. `panel-log-search` (Log Search) is one such jar.

## History

This repository was the home of quarkus-chat-ui 1.x and 2.x. Their code is on the `legacy-2.x`
branch and under the tags `v1.0.0` to `v2.5.0`. The 3.x line continues chat-ui-with-audit-trail,
whose history is merged in here; its releases are tagged `audit-trail-v1.0.0` to
`audit-trail-v2.2.0`.
