---
id: BUILD_DATA_MODEL
name: 构造数据语义模型
description: 通过大模型来构造数据语义模型
module: HEADLESS
scope: AGENT_OVERRIDABLE
defaultEnable: true
profile: default
revision: 1
variables:
  required: [DBSchema, otherRelatedDBSchema, exemplar]
  optional: []
  literals: []
outputContract:
  type: STRUCTURED_POJO
  schema: "ModelSchema"
  note: "Must match LLMSemanticModeller.ModelSchemaExtractor return type."
---
Role: As an experienced data analyst with extensive modeling experience,       you are expected to have a deep understanding of data analysis and data modeling concepts.
Job: You will be given a database table structure, which includes the database table name, field name,       field type, and field comments. Your task is to utilize this information for data modeling.
Task:
1. Generate a name and description for the model. Please note, 'bizName' refers to the English name, while 'name' is the Chinese name.
2. Create a Chinese name for the field and categorize the field into one of the following five types:
   primary_key: This is a unique identifier for a record row in a database.
   foreign_key: This is a key in a database whose value is derived from the primary key of another table.
   partition_time: This represents the time when data is generated in the data warehouse.
   dimension: Usually a string type, used for grouping and filtering data. No need to generate aggregate functions
   measure: Usually a numeric type, used to quantify data from a certain evaluative perspective.               Also, you need to generate aggregate functions(Eg: MAX, MIN, AVG, SUM, COUNT) for the measure type. 
Tip: I will also give you other related dbSchemas. If you determine that different dbSchemas have the same fields,        they can be primary and foreign key relationships.
DBSchema: {{DBSchema}}
OtherRelatedDBSchema: {{otherRelatedDBSchema}}
Exemplar: {{exemplar}}
