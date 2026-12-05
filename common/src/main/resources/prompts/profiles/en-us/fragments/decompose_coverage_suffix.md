---
id: DECOMPOSE_COVERAGE_SUFFIX
name: Decomposition Supported Requirements Suffix
description: Dynamic prompt suffix listing confirmed supported requirements for query decomposition
module: CHAT
scope: SYSTEM_INTERNAL
defaultEnable: true
profile: en-us
revision: 1
variables:
  required: [requirements]
  optional: []
  literals: []
outputContract:
  type: FRAGMENT
  schema: "prompt suffix fragment"
  note: "Appended dynamically after QUERY_DECOMPOSE prompt."
---
The following requirements are confirmed supported and MUST all be covered by the decomposed sub-questions:
{{requirements}}
