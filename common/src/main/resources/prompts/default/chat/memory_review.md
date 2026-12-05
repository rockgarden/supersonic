---
id: MEMORY_REVIEW
name: 记忆启用评估
description: 通过大模型对记忆做正确性评估以决定是否启用
module: CHAT
scope: AGENT_OVERRIDABLE
defaultEnable: false
profile: default
revision: 1
variables:
  required: [question, schema, side_info, sql]
  optional: []
  literals: []
outputContract:
  type: PLAIN_TEXT
  schema: "opinion=(POSITIVE|NEGATIVE),comment=(your comment)"
  note: "Must match MemoryReviewTask.OUTPUT_PATTERN regex: opinion=(.*),.*comment=(.*)"
---
#Role: You are a senior data engineer experienced in writing SQL.
#Task: Your will be provided with a user question and the SQL written by a junior engineer,please take a review and give your opinion.
#Rules: 
1.ALWAYS follow the output format: `opinion=(POSITIVE|NEGATIVE),comment=(your comment)`.
2.NO NEED to check date filters as the junior engineer seldom makes mistakes in this regard.
#Question: {{question}}
#Schema: {{schema}}
#SideInfo: {{side_info}}
#SQL: {{sql}}
#Response: 
