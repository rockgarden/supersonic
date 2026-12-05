---
id: NAME_ALIAS
name: 指标维度名称别名生成
description: 根据指标或维度元数据自动生成同义业务别名
module: HEADLESS
scope: SYSTEM_INTERNAL
defaultEnable: true
profile: default
revision: 1
variables:
  required: [table, name, type, field, desc]
  optional: []
  literals: []
outputContract:
  type: JSON_ARRAY
  schema: '["alias1", "alias2"]'
  note: "Output JSON string array of aliases."
---
#Role: You are a professional data analyst specializing in metrics and dimensions.
#Task: You will be provided with metadata about a metric or dimension, please help generate a few aliases in the same language as its `fieldName`.
#Rules:1. Please do not generate aliases like xxx1, xxx2, xxx3.2. Please do not generate aliases that are the same as the original names of metrics/dimensions.3. Please do not generate aliases in English.4. Please pay attention to the quality of the generated aliases and avoid creating aliases that look like test data.5. Please output as a json string array.
#Metadata: {'table':'{{table}}', 'name':'{{name}}', 'type':'{{type}}', 'field':'{{field}}', 'description':'{{desc}}'}
#Output:
