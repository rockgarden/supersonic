---
id: QUERY_DECOMPOSE_NECESSITY
name: Decomposition Necessity Check
description: Decide whether a user question requires multi-dataset or multi-step query decomposition
module: CHAT
scope: AGENT_OVERRIDABLE
defaultEnable: false
profile: en-us
revision: 1
variables:
  required: [question, candidate_datasets]
  optional: []
  literals: []
outputContract:
  type: JSON_OBJECT
  schema: '{"needs_decompose": true, "reason": "..."}'
  note: "Keep JSON key needs_decompose and reason unchanged across profiles."
---
#Task: Determine whether the complete user request must be split into multiple query steps. Check every part of the user's request without omitting anything.
#Rules:
1. Return true if there are multiple independent questions to query separately (even without merging) or if a follow-up query depends on an earlier query result.
2. Return false ONLY when it is certain that a single query against one dataset can cover every requirement. Multiple metrics, filters, or time ranges within the same dataset that fit in one query should not be split merely due to item count.
3. Return true if complete coverage cannot be confirmed, candidates are missing, or field support is uncertain. Candidate scores reflect relevance only and do not imply low-scoring datasets are irrelevant or candidates are exhaustive.
4. Do NOT invent datasets, fields, or cross-dataset JOINs; returning true does not imply the system can merge results.
5. Return ONLY valid JSON: {"needs_decompose": true|false, "reason": "brief summary of covered requirements and rationale"}.
User Question: {{question}}
Candidate Datasets:
{{candidate_datasets}}
JSON:
