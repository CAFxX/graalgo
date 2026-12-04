# Pinned coverage jars

JaCoCo **0.8.16** (EPL-2.0, the license is in each jar's `about.html`),
fetched from Maven Central 2026-12-04, each jar's sha1 verified against the
`.jar.sha1` published there; sha256 in [SHA256SUMS.txt](SHA256SUMS.txt),
verified by every coverage run ([test/lib/coverage_run.sh](../../../test/lib/coverage_run.sh)).

| File here | Maven artifact | Use |
|---|---|---|
| `jacocoagent-0.8.16.jar` | `org.jacoco:org.jacoco.agent:0.8.16`, classifier `runtime` | `-javaagent` of the measured JVMs |
| `jacococli-0.8.16.jar` | `org.jacoco:org.jacoco.cli:0.8.16`, classifier `nodeps` | the XML report |

Test tooling only: these jars are deliberately **not** in the backend's
`lib/`, which is the product's class path.
