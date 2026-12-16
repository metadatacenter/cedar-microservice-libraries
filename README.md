# cedar-microservice-libraries
Collection of utils shared by server components

[![CI](https://github.com/metadatacenter/cedar-microservice-libraries/actions/workflows/ci.yml/badge.svg?branch=develop)](https://github.com/metadatacenter/cedar-microservice-libraries/actions/workflows/ci.yml)

#### Questions

If you have questions about this repository, please subscribe to the [CEDAR Developer Support
mailing list](https://mailman.stanford.edu/mailman/listinfo/cedar-developers).
After subscribing, send messages to cedar-developers at lists.stanford.edu.



## Value constraint search comparison

The regular OpenSearch integration suite checks metadata, resource type, version, permission changes,
paging and counts. The optional [ValueConstraintSearchProbeIT](cedar-search-operations-library/src/test/java/org/metadatacenter/server/search/elasticsearch/service/ValueConstraintSearchProbeIT.java)
asks how expensive it would be to find a constraint by its explicitly listed answers.
Only the test writes these projections. It does not activate possible-value search for this resource.

Use an **offline** direct caDSR import plan for an empty inventory. Keep the plan outside Git.
Use the local feature dependencies and a disposable OpenSearch 2.19.1 cluster bound to loopback
with a separate data directory, a cluster name beginning with `vc-search-` and a non-default port.
Run from this repository after installing its dependencies. For a cluster on port 19320, run

```bash
CEDAR_OPENSEARCH_HOST=127.0.0.1 CEDAR_OPENSEARCH_REST_PORT=19320 \
./mvnw -pl cedar-search-operations-library -Popensearch-it \
  -Dit.test=ValueConstraintSearchProbeIT -Dvc.plan=/absolute/path/to/plan.json \
  -Dvc.rounds=150 -Djacoco.skip=true verify
```

The probe creates four UUID-named indices and removes them on completion. They hold the planned
fields alone, fields plus constraint metadata, explicit values on constraints, and explicit values
on both constraints and fields. All variants use the shipped mapping and one primary with no replica.
A field includes one nested name. The plan supplies the values for the two experimental variants.
The test substitutes the artifact reads and uses synthetic owners and IDs. It treats each revision
as published and queries all versions.

* `VC_CORPUS` reports the resource counts and largest enumeration.
* `VC_INDEX` reports bulk write and refresh time in milliseconds, plus segment bytes after merging.
  It excludes artifact reads, constructing the documents and the merge from the bulk timing.
* `VC_QUERY` gives the client count, variant, query, total matches and first-page p50 and p95 in
  milliseconds. One and four workers run the same shuffled queries after ten warm-up rounds.
  The worker requests 25 name-sorted results and an exact total. Timings exclude queueing before
  a worker picks up a task, the public HTTP route, graph authorization and browser rendering.

The probe checks ordinary and deep search, verifies exact totals against the input, checks the
identifier at the end of the largest list and exercises a grant and revocation. Query times are
descriptive. Compare repeated runs on the same machine. The direct plan lists explicit class labels
and answer IRIs. It cannot establish membership in branches, evaluate expressions or recover
legacy OWL mappings. A query such as `[pv]=yes AND [pv]=no` asks whether both labels occur.
Additional values and multiple distinct answers bearing the same label are possible.
