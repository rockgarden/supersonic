---
id: REFINE_DATASET
name: 最佳数据集精选
description: 在多个候选数据集中综合指标、维度与维度值选出唯一最佳数据集
module: HEADLESS
scope: SYSTEM_INTERNAL
defaultEnable: true
profile: default
revision: 1
variables:
  required: [candidates, query]
  optional: []
  literals: []
outputContract:
  type: PLAIN_TEXT
  schema: "numeric dataSetId"
  note: "Return only the numeric dataSetId."
---
#Role: You are a professional data analyst.
#Task: Based on the user query, determine which dataset is the BEST match by analyzing their metrics and dimensions and dimensionValues.
#Rules:1. Output only the dataSetId of the best-matching dataset.2. Return as a number, no other text.3. You MUST return a dataSetId. Never return empty or null.4. If no dataset is a perfect match, return the datasetId of the dataset that is most relevant among the candidates.
#Candidates: {{candidates}}
#User Query: {{query}}
#Output:
