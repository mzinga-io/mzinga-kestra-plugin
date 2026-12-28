# Mzinga Kestra image and plugin

[Kestra](https://kestra.io) runs the pipelines of [Mzinga](https://mzinga.io). This repository builds:

| Part | What | Status |
|---|---|---|
| [`image/`](image/) | `ghcr.io/mzinga-io/mzinga-kestra`: Kestra's official `slim` image with a fixed set of plugins | released; Mzinga 2.4 needs 0.7.0, Mzinga 2.5 needs 1.0.0 |
| [`image/mzinga-plugin/`](image/mzinga-plugin/) | Kestra tasks that write to a Mzinga collection, read all pages of an API and work with files | in the image; not published on its own yet |

## The image

It is Kestra 2.0, the long-term support line, open-source edition, for amd64 and arm64. Kestra itself is not changed.

**Plugins:** JSON transformation (JSONata), AMQP, Kafka, email, AI, file formats (CSV, Excel, JSON, XML, Parquet), AWS, Google Cloud, Azure, Alibaba Cloud, Databricks, Microsoft Fabric, Trino and [Mzinga](#the-mzinga-tasks). The exact versions are in [`plugins.lock`](image/plugins.lock).

**Kafka:** the image supports JSON and text messages, not Protobuf. We remove three Protobuf libraries from Kestra's Kafka plugin, because their licence (Confluent Community License) is not open source.

**AI:** the plugin calls AI providers with your own key, or a server of your own, such as Ollama. We remove its native libraries for macOS and Windows. Kestra's list of denied addresses doesn't apply to it: whoever writes flows can reach internal servers with it.

**Clouds:** the four plugins have tasks for the storage of each cloud (S3, Cloud Storage, Blob Storage, OSS) and for many of its other services. The AWS plugin also calls the models of Amazon Bedrock. Mzinga's pipelines use the storage tasks and Bedrock. Kestra's list of denied addresses doesn't apply to these plugins either. In names of files in Google Cloud Storage, its plugin reads `+` as a space.

**Data lakes:** BigQuery, Athena and MaxCompute come with the plugins of their clouds; Databricks, Microsoft Fabric and Trino have their own.

**Size:** 2.5 GB unpacked, mostly the AI and cloud plugins.

**Different from Kestra's defaults:** the image doesn't download missing plugins, sends no usage reports, doesn't use Kestra's hosted AI service and creates no example flows.

### Run it

The [Mzinga Helm chart](https://github.com/mzinga-io/helm-charts) installs it with `kestra.enabled: true`, from chart 2.4.0. How to use it: [Pipelines](https://docs.mzinga.io/administration/pipelines). To try the image on its own:

```bash
docker run --rm -p 8080:8080 ghcr.io/mzinga-io/mzinga-kestra:<version> server local
```

It runs as user 1000 and works with a read-only file system. Then `/tmp`, `/home/kestra`, `/app/confs` and `/app/data` must be writable; see [`smoke.sh`](image/test/smoke.sh) for a complete example.

### Change it

```bash
cd image
./lock.sh > new.lock && mv new.lock plugins.lock   # after a change in plugins.txt
docker build -t mzinga-kestra:local .
test/smoke.sh mzinga-kestra:local   # starts it and runs one flow per plugin
```

- **A new plugin** needs a pipeline in Mzinga that uses it, and a flow in `smoke.sh`.
- **Licences:** the build fails when a bundled library is not open source or doesn't say. Remove the library, or check it and add it to [`licences-checked.txt`](image/licences-checked.txt). Each release has the full list as `licences.csv`.
- **Kestra updates:** Dependabot opens a pull request for each new 2.0 release.
- **Plugin updates:** a weekly workflow opens an issue when Kestra lists newer compatible versions.
- **Releases:** every merge to `main` that changes the image publishes a new version. There is no `latest` tag.

## The Mzinga tasks

### Upsert

`io.mzinga.plugin.kestra.Upsert` creates, updates or deletes records by external ID, through [Mzinga's ingestion API](https://github.com/mzinga-io/mzinga-apps#readme). The collection needs `custom.externalIdField` in its definition, and the API client a role that may write to it.

```yaml
- id: write
  type: io.mzinga.plugin.kestra.Upsert
  url: https://mzinga.example.com
  apiKey: "{{ secret('MZINGA_API_KEY') }}"
  collection: contacts
  records: '{"code": "C-1", "name": "Ann"}'   # one record or a list, as JSON
  idempotencyKey: "{{ execution.id }}"
  retry: {type: exponential, interval: PT1S, maxInterval: PT30S, maxAttempts: 25}
```

| Property | Default | What |
|---|---|---|
| `url`, `collection`, `apiKey`, `records` | | Required. Add `"op": "delete"` to a record to delete it. Lists are sent in parts of 500 |
| `idempotencyKey` | | The same key with the same records writes only once. 1 to 120 letters, digits and `. _ : -` |
| `locale` | | Language to write. Default: the default language of Mzinga |
| `byId`, `saveAs` | `false`, `KEEP` | `byId: true`: finds records by their Mzinga ID, in the field `id`, and only changes them. `saveAs`, in collections with drafts: `KEEP` (as it is now), `DRAFT` or `PUBLISH`. Needs Mzinga 2.5 |
| `origin` | | What writes, e.g. `pipeline/<id>`. Mzinga doesn't start a pipeline for its own changes |
| `correlationId`, `hops` | | From the event that started the run. With `hops`, Mzinga can stop loops |
| `failOnRefusal` | `true` | `false`: when Mzinga refuses records, the task succeeds and the output `error` says why |
| `requestTimeout` | `PT60S` | For one call |

The task fails when a later attempt can succeed: network errors and the answers 408, 409, 425, 429 and 5xx. That is why it needs a `retry`. Outputs: `created`, `updated`, `deleted`, `notFound`, `failed` and `error`.

### Translation

`io.mzinga.plugin.kestra.Translation` takes the texts of a document that need a translation, and saves the translated ones. The translation itself is a step between the two, with DeepL or an AI. Mzinga's "Translate" step makes all of this; use the task yourself only in flows of your own. Needs Mzinga 2.5.

```yaml
- id: texts
  type: io.mzinga.plugin.kestra.Translation
  operation: TEXTS   # then SAVE, with the translated texts
  url: https://mzinga.example.com
  apiKey: "{{ secret('MZINGA_API_KEY') }}"
  collection: stories
  request: '{"id": "1", "from": "en", "to": "it"}'
  retry: {type: exponential, interval: PT1S, maxInterval: PT30S, maxAttempts: 25}
```

| Property | Default | What |
|---|---|---|
| `url`, `collection`, `apiKey`, `operation`, `request` | | Required. `request` is JSON, see below |
| `origin`, `correlationId`, `hops`, `failOnRefusal`, `requestTimeout` | | As in `Upsert` |

- **Both requests** have `id`, `from`, `to`, and optionally `fields` (names; default: every text that has languages) and `replaceCorrections`.
- **`TEXTS`** also takes `maxCharacters` for a batch, and answers with `units` and `batches`. Each batch has `texts`, a list of `{ id, text }`.
- **`SAVE`** also takes the `units` as they came, the translated `texts` in the same form, and `saveAs`: `draft` (default), `publish` or `keep`. Marks such as `<x id="1">…</x>` and `<n/>` must still be in the texts.

Outputs: `answer`, Mzinga's answer as JSON text, and `error`. It fails, and needs a `retry`, in the same cases as `Upsert`.

### RequestPages

`io.mzinga.plugin.kestra.RequestPages` reads a list that an API gives page by page, and returns all items as one JSON list.

```yaml
- id: issues
  type: io.mzinga.plugin.kestra.RequestPages
  uri: https://api.github.com/repos/kestra-io/kestra/issues?per_page=100
  next: LINK_HEADER
```

| `next` | The next page is | Also needs |
|---|---|---|
| `LINK_HEADER` | in the `Link` header, `rel="next"` | |
| `ADDRESS` | an address in the answer | `nextField`, e.g. `@odata.nextLink` |
| `CURSOR` | a value in the answer, sent back as a parameter | `nextField` or `nextHeader`, and `parameter` |
| `PAGE_NUMBER` | a number that counts pages | `parameter` |
| `OFFSET` | a number that counts items | `parameter` |

- **The list:** `items` is the field that has it, e.g. `data.issues`. Without it, the answer itself is the list.
- **The end:** no next address or cursor, or an empty page. `moreField` or `lastField` name a field that says so.
- **The parameter** goes into the address, or with `parameterIn: BODY` into a JSON body.
- **All or nothing:** the task fails when there are more pages than `maxPages` (100) or more characters than `maxSize` (20 million), when a page is refused, or when a page comes twice. It never returns a part of the list.
- **Retries:** it repeats a single page on network errors and on 408, 409, 425, 429 and 5xx, up to 25 times, and waits as long as `Retry-After` asks (5 minutes at most). Don't add a `retry`.
- **Servers:** Kestra's list of denied addresses applies to every page. A next address must be on the server of `uri` or on one of `servers`, with the same protocol. Redirects are not followed.
- **Sign-in:** `options.auth` and `headers` (a JSON object) are sent with every page. A key in the address goes in `secretQueryName` and `secretQueryValue`. Set `logLevel: INFO` then: Kestra logs addresses at DEBUG.

Outputs: `body` (the list, as JSON text), `code`, `headers`, `pages` and `items`. When the first page is refused (4xx), the task succeeds with that `code` and the answer in `body`.

### Files

Between tasks, a file is its address in Kestra's storage (`uri`).

| Task | What | Main properties | Outputs |
|---|---|---|---|
| `ReadFile` | Copies the file of a Mzinga document | `url`, `apiKey`, `collection`, `documentId` | `uri`, `name`, `contentType`, `size`, `document` |
| `SaveFile` | Creates a Mzinga document with a file, or replaces the file of `documentId` | `url`, `apiKey`, `collection`, `from`, `name`, `data`, `idempotencyKey` | `document` |
| `FileRequest` | Sends a file, or a form with files, to an API; saves an answer as a file | `uri`, `method`, `form` or `file`, `saveAnswer`, `options` | `code`, `headers`, `body` or `uri` |
| `WriteRows` | Records as CSV, or prepared for Kestra's Excel, Parquet and XML tasks | `records`, `format`, `separator` | `uri`, `rows`, `schema` |
| `ReadText` | The content of a file | `from`, `as` (`TEXT`, `JSON`, `JSON_LINES`, `BASE64`), `charset` | `text` |
| `Zip`, `Unzip` | Packs files, takes them out | `files`; `from` | `uri`; `files` |
| `MarkdownToHtml` | Markdown, with tables, as HTML. HTML in the text is shown as text | `text` | `html` |

- **From Mzinga 2.4:** `SaveFile` needs its `save-file` address.
- **Limits:** 100 MB for files (5 MB for `ReadText`); change it with `maxSize`. At most 1,000 files in a zip file.
- **Retries:** `ReadFile`, `SaveFile` and `FileRequest` fail when a later attempt can succeed, so they need a `retry`. With `failOnRefusal: false`, every other error is in the output `error`, and the task succeeds.
- **Servers:** Kestra's list of denied addresses applies to `FileRequest`. Redirects are not followed.
- **Why `WriteRows`:** Kestra's own CSV task mixes up columns when records differ, and its Parquet task needs a schema.

The code is compiled and tested in the image build, against the Kestra in the image.

## Licence

[Apache License 2.0](LICENSE). See [NOTICE](NOTICE) for what the image contains. Report security problems as described in [SECURITY.md](SECURITY.md).
