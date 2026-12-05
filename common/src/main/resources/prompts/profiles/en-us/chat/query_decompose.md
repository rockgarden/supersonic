---
id: QUERY_DECOMPOSE
name: Multi-Dataset Query Decomposition
description: Decompose a user question into dataset-bound atomic sub-questions
module: CHAT
scope: AGENT_OVERRIDABLE
defaultEnable: false
profile: en-us
revision: 1
variables:
  required: [question, candidate_datasets]
  optional: []
  literals: [slot, "1", "2"]
outputContract:
  type: JSON_ARRAY
  schema: '[{"id": 1, "dataSetId": 10, "rewrittenQuestion": "...", "dependsOn": null, "dependencySlot": null}]'
  note: "Keep JSON keys and {{slot}} placeholder convention unchanged across profiles."
---
Decompose the user question into independently executable sub-questions. Return ONLY a JSON array where each element has 1-based contiguous id, dataSetId, and rewrittenQuestion; dependent items may include dependsOn (upstream sub-question id) and dependencySlot. dependsOn MUST be an integer or null, never an array; never output []. Dependency placeholders inside rewrittenQuestion MUST strictly use {{slot}} and NEVER numbered placeholders like {{1}} or {{2}}. dependencySlot MUST be an actual column name returned by the upstream query (e.g., page, department). Only declare a dependency when a later sub-question genuinely requires an upstream result on the same business field; unrelated questions must remain independent. Cover every independent user request completely without dropping any part. Use ONLY candidate datasets and preserve the user's metrics, filters, time ranges, granularity, and language without fabricating conditions or columns.
User Question: {{question}}
Candidate Datasets:
{{candidate_datasets}}
JSON:
