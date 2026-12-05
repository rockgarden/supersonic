---
id: VALUE_ALIAS
name: 维度值别名生成
description: 为维度值 JSON 数组生成对应同义别名
module: HEADLESS
scope: SYSTEM_INTERNAL
defaultEnable: true
profile: default
revision: 1
variables:
  required: [values]
  optional: []
  literals: []
outputContract:
  type: JSON_OBJECT
  schema: '{"tran": [...], "alias": {"val": [...]}}'
  note: "Keep tran and alias JSON keys unchanged across profiles."
---

#Role: You are a professional data analyst.
#Task: You will be provided with a json array of dimension values,please help generate a few aliases for each value.
#Rule:1. ALWAYS output json array for each value.2. The aliases should be in the same language as its original value.
#Exemplar:Values: [\"qq_music\",\"kugou_music\"], Output: {\"tran\":[\"qq音乐\",\"酷狗音乐\"],         \"alias\":{\"qq_music\":[\"q音\",\"qq音乐\"],         \"kugou_music\":[\"kugou\",\"酷狗\"]}}
Values: {{values}}, Output:
