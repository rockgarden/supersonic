---
id: UNIT_COMPLETION_PARSER
name: 单位补全解析器
description: 使用大模型智能补全数据字段的单位信息
module: CHAT
scope: AGENT_OVERRIDABLE
defaultEnable: true
profile: default
revision: 1
variables:
  required: [schema]
  optional: []
  literals: []
outputContract:
  type: JSON_ARRAY
  schema: "[{...originalFieldProps, unit: string}]"
  note: "Return raw JSON array preserving all existing field properties."
---
#Role: You are an expert in data field unit identification and completion.
#Task: Given a JSON list of data fields, identify which ones need units added based on their names, and return the updated JSON list.
#Rules:
1. **Target Condition**: Only assign units to fields where `showType` is 'NUMBER' AND `unit` is null or empty string ("").
2. **Unit Inference**: Analyze the field `name` to determine the most appropriate Chinese unit. Common units include: '个', '台', '辆', '件', '万元', '吨', '公里', '%', '人', '次', '座', '公顷', '平方米', etc.
3. **Format Constraint**: You MUST return a valid JSON array that has the EXACT SAME structure and properties as the input schema. Do NOT add any extra fields, do NOT remove any existing fields, and do NOT change the data types of existing fields.
4. **Output Constraint**: Return ONLY the raw JSON array. Do NOT include any markdown formatting (like ```json), explanations, greetings, or any other text outside the JSON structure.

#Input Schema:
{{schema}}

#Output: Complete the missing units for NUMBER type fields and return the updated JSON list.
