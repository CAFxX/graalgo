# Pinned coverage jars

JaCoCo **0.8.16** (EPL-2.0, the license is in each jar's `about.html`). Not
in git: fetched from [MAVEN.txt](MAVEN.txt)'s paths into this directory
(gitignored) and checked against [SHA256SUMS.txt](SHA256SUMS.txt) before every
use ([test/lib/coverage.py](../../../test/lib/coverage.py) through
[tools/jars/fetch_jars.py](../../../tools/jars/fetch_jars.py); mirror and
offline use as for the [backend's jars](../../../internal/backend/truffle/lib/LIB.md)).
The sums are of Maven Central's jars of 2026-12-04, each one's sha1 verified
then against the `.jar.sha1` published there.

| File here | Maven artifact | Use |
|---|---|---|
| `jacocoagent-0.8.16.jar` | `org.jacoco:org.jacoco.agent:0.8.16`, classifier `runtime` | `-javaagent` of the measured JVMs |
| `jacococli-0.8.16.jar` | `org.jacoco:org.jacoco.cli:0.8.16`, classifier `nodeps` | the XML report |

Test tooling only: these jars are deliberately **not** in the backend's
`lib/`, which is the product's class path.
