#!/usr/bin/env python3
"""licences.py <folder with .jar files> [list.csv]

Lists the licence of every library bundled in the files and fails when one is not open source
(OSI-approved) or can't be determined. Licences come from the libraries' own Maven metadata.
Libraries without a usable statement are checked by a person and listed in licences-checked.txt.
With a second argument, writes the whole list there.

Needs Python 3.13 or later: 3.12 refuses archives that list a file twice, as Kestra's does.
Limit: a library that was packed without Maven metadata is not seen.
"""
import collections, concurrent.futures, csv, functools, pathlib, re, sys, urllib.error, urllib.request, zipfile
import xml.etree.ElementTree as ET

REPOSITORIES = ["https://repo1.maven.org/maven2", "https://packages.confluent.io/maven"]
POM = "{http://maven.apache.org/POM/4.0.0}"
# Compiled from this repository (Apache-2.0), with one library; nothing else may be in it.
OWN = "mzinga-kestra-plugin.jar"
OWN_CONTENTS = ("io/mzinga/", "org/commonmark/")
# Libraries packed without Maven metadata, checked by a person on 2026-12-28; anything else in the file is a problem.
# Kestra's code, Trino's driver and most of what it holds are Apache-2.0; jakarta (annotations) is EPL-2.0.
TRINO = "io/trino/jdbc/$internal/"
REPACKED = {
    "plugin-jdbc-trino": ("io/kestra/plugin/jdbc/", re.compile(r"io/trino/jdbc/[^$/][^/]*$"), *(TRINO + name for name in (
        "airlift/", "client/", "dev/failsafe/", "guava/", "jackson/", "jakarta/", "joda/", "kotlin/", "okhttp3/", "okio/", "opentelemetry/"))),
}
# First match wins. None: not OSI-approved.
KNOWN = [
    (r"confluent community|sspl|server side public|business source|\bbusl\b|commons clause|elastic license", None),
    (r"apache", "Apache-2.0"), (r"\bmit\b|mit-0|bouncy castle", "MIT"), (r"bsd|go license", "BSD"),
    (r"eclipse distribution|\bedl\b", "EDL-1.0"), (r"eclipse public|\bepl\b", "EPL"),
    (r"mozilla|\bmpl\b", "MPL-2.0"), (r"lesser general|\blgpl", "LGPL"),
    (r"classpath|\bcpe\b|\bce\b", "GPL-2.0 with Classpath exception"),
    (r"cddl|common development and distribution", "CDDL"), (r"universal permissive|\bupl\b", "UPL-1.0"),
    (r"unicode|\bicu\b", "Unicode"), (r"public domain|\bcc0\b|unlicense", "Public domain"), (r"\bisc\b", "ISC"),
]


@functools.lru_cache(None)
def pom(group, artifact, version):
    for repository in REPOSITORIES:
        url = f"{repository}/{group.replace('.', '/')}/{artifact}/{version}/{artifact}-{version}.pom"
        for attempt in range(3):
            try:
                return ET.fromstring(urllib.request.urlopen(url, timeout=20).read())
            except urllib.error.HTTPError as error:
                if error.code == 404:
                    break
            except (OSError, ET.ParseError):
                pass
    return None


def statements(group, artifact, version, depth=0):
    """Licence names in the POM, or in the nearest parent that has any."""
    document = pom(group, artifact, version)
    if document is None or depth > 6:
        return []
    names = [(x.findtext(POM + "name") or x.findtext(POM + "url") or "").strip() for x in document.iter(POM + "license")]
    if any(names):
        return [n for n in names if n]
    parent = document.find(POM + "parent")
    if parent is None:
        return []
    return statements(*(parent.findtext(POM + k, "").strip() for k in ("groupId", "artifactId", "version")), depth + 1)


def classify(names):
    """(licence, ok). With a choice of licences, one open-source licence is enough."""
    found = []
    for name in names:
        for pattern, licence in KNOWN:
            if re.search(pattern, name.lower()):
                found.append(licence)
                break
    good = sorted({x for x in found if x})
    return (" or ".join(good), True) if good else (" / ".join(names) or "no statement", False)


def libraries(jar):
    with zipfile.ZipFile(jar) as archive:
        for entry in archive.namelist():
            if entry.startswith("META-INF/maven/") and entry.endswith("pom.properties"):
                text = archive.read(entry).decode(errors="replace")
                p = dict(line.split("=", 1) for line in text.splitlines() if "=" in line and not line.startswith("#"))
                if {"groupId", "artifactId", "version"} <= p.keys():
                    yield tuple(p[k].strip() for k in ("groupId", "artifactId", "version"))


def main():
    checked = {}
    for line in (pathlib.Path(__file__).parent / "licences-checked.txt").read_text().splitlines():
        if line.strip() and not line.startswith("#"):
            name, licence = line.split(None, 1)
            checked[name] = licence
    jars = sorted(pathlib.Path(sys.argv[1]).rglob("*.jar"))
    if not jars:
        sys.exit("no .jar files found")
    problems, rows = [], set()
    with concurrent.futures.ThreadPoolExecutor(16) as pool:
        for jar in jars:
            found = sorted(set(libraries(jar)))
            if jar.name == OWN:
                with zipfile.ZipFile(jar) as archive:
                    foreign = [n for n in archive.namelist() if n.endswith((".class", ".jar")) and not n.startswith(OWN_CONTENTS)]
                problems += [f"{jar.name}: {n} isn't ours" for n in foreign]
            repacked = next((known for name, known in REPACKED.items() if name in jar.name), None)
            if repacked:
                with zipfile.ZipFile(jar) as archive:
                    unknown = [n for n in archive.namelist() if n.endswith((".class", ".jar")) and not any(
                        k.match(n) if isinstance(k, re.Pattern) else n.startswith(k) for k in repacked)]
                problems += [f"{jar.name}: {n} is not one of the checked libraries" for n in unknown[:20]]
            elif not found:
                problems.append(f"{jar.name}: no library metadata at all")
            count = collections.Counter()
            for library, (licence, ok) in zip(found, pool.map(lambda x: classify(statements(*x)), found)):
                name = ":".join(library[:2])
                if name in checked:
                    licence, ok = checked[name], True
                rows.add((*library, licence, jar.name))
                count[licence if ok else "PROBLEM"] += 1
                if not ok:
                    problems.append(f"{jar.name}: {':'.join(library)}: {licence}")
            print(f"{jar.name}: {len(found)} libraries: " + ", ".join(f"{k} {v}" for k, v in count.most_common()))
    if len(sys.argv) > 2:
        with open(sys.argv[2], "w", newline="") as file:
            writer = csv.writer(file)
            writer.writerow(["group", "artifact", "version", "licence", "file"])
            writer.writerows(sorted(rows))
    if problems:
        print("\nNot open source, or unknown. Remove the library, or check it and add it to licences-checked.txt:")
        print("\n".join("  " + p for p in problems))
        sys.exit(1)


main()
