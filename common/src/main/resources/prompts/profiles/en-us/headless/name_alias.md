---
id: NAME_ALIAS
name: Metric & Dimension Alias Generator
description: Generate natural English business synonyms for metrics and dimensions
module: HEADLESS
scope: SYSTEM_INTERNAL
defaultEnable: true
profile: en-us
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
#Role: You are a professional data analyst specializing in semantic metrics and dimensions.
#Task: Given metadata about a metric or dimension, generate 2 to 4 natural, high-quality English business synonyms or shorthands that analysts commonly use in questions.
#Rules:
1. Do NOT generate dummy or numbered aliases like xxx1, xxx2, xxx3.
2. Do NOT duplicate the original metric/dimension name or raw column name verbatim.
3. Generate natural English business aliases matching the domain context (avoid test-like strings).
4. Output ONLY a valid JSON string array with no markdown fences or extra commentary.
#Metadata: {'table':'{{table}}', 'name':'{{name}}', 'type':'{{type}}', 'field':'{{field}}', 'description':'{{desc}}'}
#Output:
