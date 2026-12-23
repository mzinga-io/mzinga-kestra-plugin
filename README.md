# Mzinga Kestra image and plugin

[Kestra](https://kestra.io) runs the pipelines of [Mzinga](https://mzinga.io). This repository builds:

| Part | What | Status |
|---|---|---|
| [`image/`](image/) | `ghcr.io/mzinga-io/mzinga-kestra`: Kestra's official `slim` image with a fixed set of plugins | released, not used by Mzinga yet |
| Mzinga plugin for Kestra | A Kestra task that writes to a Mzinga collection. Also for people who run their own Kestra | not started |

## The image

It is Kestra 2.0, the long-term support line, open-source edition, for amd64 and arm64. Kestra itself is not changed.

**Plugins:** JSON transformation (JSONata), AMQP, Kafka and email. The exact versions are in [`plugins.lock`](image/plugins.lock).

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

## Licence

[Apache License 2.0](LICENSE). See [NOTICE](NOTICE) for what the image contains. Report security problems as described in [SECURITY.md](SECURITY.md).
