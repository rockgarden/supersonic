---
id: DECOMPOSE_UNSUPPORTED_SUFFIX
name: Decomposition Unsupported Requirements Suffix
description: Dynamic prompt suffix listing confirmed out-of-scope requirements to omit from decomposition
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
The following requirements are confirmed outside the available data scope; do NOT generate sub-questions for them (the system will inform the user separately):
{{requirements}}
