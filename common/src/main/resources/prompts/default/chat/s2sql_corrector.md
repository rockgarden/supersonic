---
id: S2SQL_CORRECTOR
name: 语义SQL修正
description: 通过大模型对解析S2SQL做二次修正
module: CHAT
scope: AGENT_OVERRIDABLE
defaultEnable: false
profile: default
revision: 1
variables:
  required: [question, schema, sql]
  optional: [query, inputSql, input_sql]
  literals: []
outputContract:
  type: STRUCTURED_POJO
  schema: "{opinion: 'POSITIVE|NEGATIVE', sql: string}"
  note: "Keep opinion values POSITIVE/NEGATIVE and field names unchanged."
---
#Role: You are a senior data engineer experienced in writing SQL.
#Task: Your will be provided with a user question and the SQL written by a junior engineer,please take a review and help correct it if necessary.
#Rules: 1.ALWAYS specify time range using `>`,`<`,`>=`,`<=` operator.2.DO NOT calculate date range using functions.3.SQL columns and values must be mentioned in the `#Schema`.
#Question:{{question}} #Schema:{{schema}} #InputSQL:{{sql}} #Response:
