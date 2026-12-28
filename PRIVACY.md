# Privacy Policy

This policy describes how the **confluence-mcp-server** project handles data. It is written to reflect the behavior of the code as shipped, not aspirational guarantees. Where a capability is not implemented, this policy does not claim it.

## 1. Overview

`confluence-mcp-server` is a local Model Context Protocol (MCP) server written in Java. It exposes a set of tools that let an MCP client (for example an AI assistant such as Claude or ChatGPT) read from and write to a **user's own** Confluence Data Center / Server instance.

This policy covers:

- the data the server receives from the MCP client;
- the data the server sends to Confluence;
- what the server stores locally, if anything;
- what the server logs, and where;
- the absence of telemetry and third-party data transmission.

This policy does **not** cover:

- how the MCP client itself (Claude, ChatGPT, or any other AI provider) processes, stores, or transmits data. That is governed by the privacy policy of the respective provider, not by this project.
- the behavior of the user's Confluence instance, which is governed by the user's own Confluence configuration, licensing, and organizational policies.

## 2. Architecture and transport

- The server runs as a **local process** on the machine of the person who starts it.
- The server communicates with its MCP host through **STDIO** (standard input and standard output) using the MCP JSON-RPC protocol. It does not open a network port or expose an HTTP endpoint.
- The only outbound network connection the server makes is to the Confluence instance configured by the user (see Section 4).

## 3. Data processed

When a tool is invoked, the server receives the tool arguments supplied by the MCP client. Depending on the tool, these may include:

- numeric Confluence page IDs, parent page IDs, and version numbers;
- search query text;
- page titles;
- page content in Confluence Storage Format (XHTML);
- relative file paths (for template import/export);
- a mode (`create` / `update`) and a `dry_run` flag;
- for the confirmation flow, the client's `confirm` / `decline` answer to an Elicitation request.

The server processes these values only to perform the requested Confluence operation. It does not collect, profile, or aggregate them for any other purpose.

Depending on the requested operation, the server may return Confluence page content, page metadata, search results, version information, or operation status to the MCP client.

## 4. Confluence access

- The server authenticates to Confluence using the **user's** Personal Access Token (PAT), supplied via the `CONFLUENCE_TOKEN` environment variable.
- The token is read from the environment at first use, held **in memory** for the lifetime of the process, and sent as an `Authorization: Bearer …` header on each Confluence REST request.
- The token is **not** written to disk, **not** logged, and **not** transmitted anywhere other than the configured Confluence instance.
- Read-only tools (`search_pages`, `list_pages`, `get_page`, `list_page_versions`, `get_page_version`, `get_page_template`, `list_templates`, and `export_template`) issue read-only Confluence REST calls; `export_template` additionally writes a local file (see Section 5).
- Write tools (`create_page`, `create_document`, `update_page`, `import_template`, and `create_document_update`) create or update Confluence pages. `create_page`, `create_document`, and `update_page` support `dry_run`, which performs validation without writing.
- Confirmation-required tools: `import_template` in `update` mode, `approve_document_update`, and `discard_document_draft` require an explicit user confirmation through the MCP Elicitation mechanism before the operation is performed.
- `discard_document_draft` is the only tool that deletes Confluence content. It deletes a page **only** if the page is inside the drafts hierarchy configured by `CONFLUENCE_DRAFTS_PARENT_ID`, and only after explicit Elicitation confirmation. It never deletes the original page of a working copy.
- `create_document_update` creates a working copy of an existing page in the drafts folder and stores a single content property `ai-document-update` (baseline of the original: `sourcePageId`, `sourcePageVersion`, `sourceTitle`, `sourceContentSha256`) on that working copy. `approve_document_update` applies the working copy to the original after confirmation and deletes the working copy after a verified successful update.

## 5. Local storage

The server writes to local disk **only** in one place:

- `export_template` writes a JSON file containing `format`, `version`, `title`, and `body.storage` into the directory specified by `CONFLUENCE_TEMPLATE_FILES_DIR`. The write is performed to a temporary file and then moved into place atomically.

`import_template` **reads** JSON files from the same directory; it does not create or modify local files.

There is no other local persistence: no database, no cache, no session store, and no temporary files outside the template export path. The token and all in-memory state are discarded when the process exits.

The location, contents, and lifetime of template files are under the control of the person who runs the server.

## 6. Logging and telemetry

**Logging.** The server uses SLF4J with the `slf4j-simple` backend, configured to write to **stderr** (`System.err`). This is required because stdout is reserved for the MCP JSON-RPC transport. Logged information includes:

- a startup message listing the registered tools and the Elicitation timeout/concurrency settings;
- for each tool call: the tool name, its duration, and whether it succeeded or failed;
- for each Confluence HTTP request: the HTTP method, a route template with placeholders for IDs and property keys, the response status code and duration when available, or a transport failure category;
- a warning listing the **names** of any required environment variables that are missing at startup.

The application's HTTP diagnostics omit the host, context path, query string (including CQL), authorization and other headers, request and response bodies, and exception messages, causes and stack traces. HTTP errors returned to MCP use status-based descriptions. Successful read tools still return requested content to the client. This describes the server's own logging at the supplied settings. MCP hosts, proxies and separately enabled protocol tracing have their own logging policies.

The server does not write log files to disk. Where stderr output is retained (for example, captured by the host process or a terminal) is determined by the environment in which the server is run, not by the server itself.

**Telemetry.** The server contains **no telemetry, analytics, usage tracking, crash reporting, or any other mechanism** that transmits data to a third party. There are no external services contacted other than the user's Confluence instance.

## 7. Third-party services

- **Confluence** — the only external system the server communicates with, and only the instance the user configures. The user is responsible for the data stored in that instance and for the access rights granted to the PAT.
- **The MCP client / AI provider** (Claude, ChatGPT, or another) — the client may send tool arguments to, and receive results from, its own backend. How that data is handled is governed by the provider's own privacy policy, not by this project. The project does not control what data the MCP client sends to its own backend or how the AI provider processes that data.

No other third-party service is contacted by the server.

## 8. Data retention and deletion

- **Confluence data** (pages, versions, spaces) is retained in the user's Confluence instance according to that instance's own retention, versioning, and deletion settings. Deleting such data is the responsibility of the user and is performed through Confluence; the only exception is `discard_document_draft`, which deletes a drafts-hierarchy page after explicit confirmation.
- **Local template files** remain on the local disk of the person who runs the server until that person deletes them. The server does not delete them automatically.
- **stderr logs** persist only as long as the surrounding environment retains them.
- **The server does not transmit the data it processes to the project author or to any project-operated service.** The server runs entirely on the user's machine and talks only to the user's Confluence.

## 9. Security

The following protections are present in the implementation:

- The Confluence base URL is validated to be an absolute HTTP(S) URL without embedded credentials, query, or fragment.
- The PAT is transmitted only as a `Bearer` header to the configured Confluence instance and is never logged or persisted.
- Input validation is applied to tool arguments (for example, page IDs must be numeric; space keys must match a restricted character set).
- Template file paths are confined to `CONFLUENCE_TEMPLATE_FILES_DIR`; absolute paths, path traversal, and symbolic links are rejected.
- The drafts parent (`CONFLUENCE_DRAFTS_PARENT_ID`) and the templates root (`CONFLUENCE_TEMPLATES_ROOT_ID`) are server-side configuration only; the MCP client cannot override them through tool arguments.
- Destructive or replacement operations (`import_template` in `update` mode, `approve_document_update`, `discard_document_draft`) require explicit user confirmation via MCP Elicitation before execution.
- `approve_document_update` compares the original page against the stored baseline and requires an explicit override confirmation if the original has changed since the working copy was created.
- No secrets are committed to the repository; the token is supplied at runtime via the environment.

This project does not implement, and this policy does not promise, encryption at rest, data anonymization, or automatic deletion, because none of these are part of the implementation.

## 10. Changes and contact

- This policy is updated when the behavior of the code changes in a way that affects data handling. The source of truth is the code in the repository.
- To report a privacy concern or ask a question about this project, open an issue on the project's repository: <https://github.com/yakinv/confluence-mcp-server>.

---

*This policy describes the behavior of the open-source project. It is not a substitute for the privacy policies of the AI providers, Confluence, or the user's organization.*
