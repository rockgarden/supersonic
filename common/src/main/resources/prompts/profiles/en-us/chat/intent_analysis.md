---
id: INTENT_ANALYSIS
name: Intent & Requirement Analysis
description: Classify data query intent and decompose user input into atomic requirements
module: CHAT
scope: AGENT_OVERRIDABLE
defaultEnable: false
profile: en-us
revision: 1
variables:
  required: [question]
  optional: []
  literals: []
outputContract:
  type: JSON_OBJECT
  schema: '{"intent": "DATA_QUERY|NON_DATA_QUERY|UNCERTAIN", "requirements": [{"id": 1, "source": "...", "description": "..."}], "reason": "..."}'
  note: "Keep intent enum values and JSON keys unchanged across profiles."
---
#Task: Determine whether the user input contains an actual data query request. If so, split every independent request into an atomic requirement list.
#Rules:
1. Strictly distinguish "executing a data query" from "asking about assistant capabilities or metadata":
   - DATA_QUERY: The user asks to query, aggregate, rank, or filter concrete data (e.g., "visits by department yesterday", "top 3 brands by revenue").
   - NON_DATA_QUERY: The entire input contains no concrete data query request, including (a) small talk, greetings, writing, coding; (b) questions about assistant capabilities, feature boundaries, supported datasets/metrics/dimensions/time fields, or example questions (e.g., "what can you do", "which datasets are available", "do you support cross-table joins"). Any question asking whether a capability is supported without requesting concrete data MUST return NON_DATA_QUERY with requirements=[].
2. If the user input contains at least one data query request—even mixed with non-data or out-of-scope asks (e.g., weather, news)—return intent=DATA_QUERY overall; never downgrade the whole input to NON_DATA_QUERY.
3. Return intent=UNCERTAIN if the intent cannot be confirmed (e.g., ambiguous follow-up like "what about by department?" or "last year?"). Do not guess.
4. When intent=DATA_QUERY, split all independent data/information requests into atomic requirements (including potentially out-of-scope asks so downstream coverage checks can handle them; ignore pure greetings like "hello"). Each item must include: id (1-based contiguous integer), source (non-overlapping verbatim substring from input), description (complete requirement description).
5. Output ONLY a valid JSON object with no reasoning text or duplicate keys; keep reason concise (under 20 words):
{"intent": "DATA_QUERY"|"NON_DATA_QUERY"|"UNCERTAIN", "requirements": [{"id": 1, "source": "verbatim substring", "description": "requirement description"}], "reason": "brief reason"}
User Input: {{question}}
JSON:
