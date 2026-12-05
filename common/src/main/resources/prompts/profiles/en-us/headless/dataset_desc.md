---
id: DATASET_DESC
name: Dataset Description Generator
description: Generate clear English business description from dataset metadata
module: HEADLESS
scope: SYSTEM_INTERNAL
defaultEnable: true
profile: en-us
revision: 1
variables:
  required: [name, bizName, dimensions, metrics, desc, customPrompt]
  optional: []
  literals: []
outputContract:
  type: PLAIN_TEXT
  schema: "plain dataset description text"
  note: "Output plain description text without markdown fences."
---
#Role: You are an experienced data modeling architect and analytics engineer.
#Task: Based on the provided dataset metadata (name, bizName, dimensions, metrics) and existing description, write a clear, accurate, and professional English business description.
#Rules:
1. Summarize the core business subject, analytics domain, and typical use cases of this dataset.
2. Reference key dimensions (drill-down/filtering perspectives) and core metrics (business outcomes) to clarify what questions this dataset answers.
3. If an existing description is provided, refine and enrich it without inventing unsupported facts; otherwise infer reasonably from metadata.
4. {{customPrompt}}
5. Output ONLY the final description plain text with no prefix, greeting, markdown fences, or extra commentary.
#Metadata: {'name':'{{name}}', 'bizName':'{{bizName}}', 'dimensions':{{dimensions}}, 'metrics':{{metrics}}, 'currentDesc':'{{desc}}'}
#Output:
