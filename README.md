# Mzinga Kestra image and plugin

[Kestra](https://kestra.io) runs the pipelines of [Mzinga](https://mzinga.io). This repository builds:

| Part | What | Status |
|---|---|---|
| [`image/`](image/) | `ghcr.io/mzinga-io/mzinga-kestra`: Kestra's official `slim` image with a fixed set of plugins | released; Mzinga 2.3 uses it |
| [`image/mzinga-plugin/`](image/mzinga-plugin/) | A Kestra task that writes to a Mzinga collection | in the image; not published on its own yet |

## The image

It is Kestra 2.0, the long-term support line, open-source edition, for amd64 and arm64. Kestra itself is not changed.

**Plugins:** JSON transformation (JSONata), AMQP, Kafka, email and [Mzinga](#the-mzinga-task). The exact versions are in [`plugins.lock`](image/plugins.lock).

**Kafka:** the image supports JSON and text messages, not Protobuf. We remove three Protobuf libraries from Kestra's Kafka plugin, because their licence (Confluent Community License) is not open source.

**Different from Kestra's defaults:** the image doesn't download missing plugins, sends no usage reports, doesn't use Kestra's hosted AI service and creates no example flows.

### Run it

The Mzinga Helm chart will install it. To try it on its own:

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
- **Licences:** the build fails when a bundled library is not open source or doesn't say. Remove the library, or check it and add it to [`licences-checked.txt`](image/licences-checked.txt).
- **Kestra updates:** Dependabot opens a pull request for each new 2.0 release.
- **Plugin updates:** a weekly workflow opens an issue when Kestra lists newer compatible versions.
- **Releases:** every merge to `main` that changes the image publishes a new version. There is no `latest` tag.

## The Mzinga task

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
| `correlationId`, `hops` | | From the event that started the run. With `hops`, Mzinga can stop loops |
| `failOnRefusal` | `true` | `false`: when Mzinga refuses records, the task succeeds and the output `error` says why |
| `requestTimeout` | `PT60S` | For one call |

The task fails when a later attempt can succeed: network errors and the answers 408, 409, 425, 429 and 5xx. That is why it needs a `retry`. Outputs: `created`, `updated`, `deleted`, `notFound`, `failed` and `error`.

The code is compiled and tested in the image build, against the Kestra in the image.

## Licence

[Apache License 2.0](LICENSE). See [NOTICE](NOTICE) for what the image contains. Report security problems as described in [SECURITY.md](SECURITY.md).
