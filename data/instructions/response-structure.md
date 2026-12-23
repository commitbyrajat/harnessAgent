# Employee management response structure

## Profile

| Setting | Value |
| --- | --- |
| Team/domain | Employee management |
| Profile ID | `default` |
| Contract version | `1` |
| Output format | Markdown inside the existing `reply` string |
| Indexed source | `response-structure.md` |

## Response layout

Use these sections in the listed order for every supported outcome:

| Section | Content |
| --- | --- |
| `Summary` | A concise description of the observed outcome. |
| `Details` | The complete canonical answer, unchanged, including any confirmation question. |
| `Next action` | The existing approval or clarification request, or `No further action requested.` |

For example, a confirmation response is rendered as:

```markdown
## Summary

Awaiting approval.

## Details

Confirm deletion of record REC-123?

## Next action

Reply Yes to approve or No to cancel.
```

## Indexed contract

The JSON block below contains the requirements passed to the middleware and model.
`presentationRules` defines shared rules; `sectionRequirements` describes each section;
`outcomes` defines the required headings; `examples` illustrates their contents.

Index the complete block with both markers intact. The application retrieves this
contract from GraphRAG; it does not read the local file at runtime.

<!-- response-structure:start -->
```
{
  "profile": "default",
  "version": "1",
  "format": "markdown",
  "manifest": {
    "profile": "default",
    "version": "1",
    "parts": [
      "contract"
    ],
    "complete": true
  },
  "guidance": "Return concise employee-management responses using the required sections in order. Apply the presentation rules and section requirements below. Examples supply section contents; render them as Markdown headings and text, not as JSON.",
  "presentationRules": [
    "Report only facts present in the canonical answer or actual tool results.",
    "Preserve the complete canonical answer exactly in Details, including any confirmation question.",
    "Keep employee identifiers, counts, currencies, units, dates and supplied timestamp time zones unchanged.",
    "Do not invent identifiers, results, dates, currency conversions or successful operations.",
    "Do not add personal data. Security policies, business rules and tool instructions take precedence.",
    "If information is missing, state that it is unknown rather than inventing a value.",
    "Describe failed or partially completed operations accurately; never present them as completed.",
    "Do not propose or execute additional operations to satisfy presentation requirements."
  ],
  "sectionRequirements": {
    "Summary": "Briefly describe the observed outcome without inventing success.",
    "Details": "Include the complete canonical answer unchanged. Retain the exact action, target, confirmation question and useful failure details.",
    "Next action": "Preserve any confirmation question or request for missing information. If none applies, say No further action requested."
  },
  "outcomes": {
    "completed": {
      "sections": [
        "Summary",
        "Details",
        "Next action"
      ]
    },
    "partial": {
      "sections": [
        "Summary",
        "Details",
        "Next action"
      ]
    },
    "needs_confirmation": {
      "sections": [
        "Summary",
        "Details",
        "Next action"
      ]
    },
    "needs_clarification": {
      "sections": [
        "Summary",
        "Details",
        "Next action"
      ]
    },
    "cancelled": {
      "sections": [
        "Summary",
        "Details",
        "Next action"
      ]
    },
    "no_action": {
      "sections": [
        "Summary",
        "Details",
        "Next action"
      ]
    }
  },
  "examples": [
    {
      "outcome": "completed",
      "canonicalAnswer": "Found 2 employees.",
      "sectionContents": {
        "Summary": "Search completed.",
        "Details": "Found 2 employees.",
        "Next action": "No further action requested."
      }
    },
    {
      "outcome": "partial",
      "canonicalAnswer": "One update succeeded; the second update failed.",
      "sectionContents": {
        "Summary": "Partially completed.",
        "Details": "One update succeeded; the second update failed.",
        "Next action": "Review the failed update before requesting further action."
      }
    },
    {
      "outcome": "needs_confirmation",
      "canonicalAnswer": "Confirm deletion of record REC-123?",
      "sectionContents": {
        "Summary": "Awaiting approval.",
        "Details": "Confirm deletion of record REC-123?",
        "Next action": "Reply Yes to approve or No to cancel."
      }
    },
    {
      "outcome": "needs_clarification",
      "canonicalAnswer": "Which employee record should be updated?",
      "sectionContents": {
        "Summary": "More information is required.",
        "Details": "Which employee record should be updated?",
        "Next action": "Provide the employee record identifier."
      }
    },
    {
      "outcome": "cancelled",
      "canonicalAnswer": "Cancelled. The pending operation was not executed.",
      "sectionContents": {
        "Summary": "Cancelled.",
        "Details": "Cancelled. The pending operation was not executed.",
        "Next action": "No further action requested."
      }
    },
    {
      "outcome": "no_action",
      "canonicalAnswer": "There is no pending confirmation. Please state the task you want to perform.",
      "sectionContents": {
        "Summary": "No action taken.",
        "Details": "There is no pending confirmation. Please state the task you want to perform.",
        "Next action": "State the task you want to perform."
      }
    }
  ]
}
```
<!-- response-structure:end -->

## Customize and publish

1. Update the profile, presentation rules, section requirements and examples for the team.
   Keep all six outcome entries and their required section order.
2. Set the same profile and version in the contract and its manifest. Publish changes
   as a new immutable version.
3. Use a unique source basename for each team/version, such as
   `employee-response-structure-v2.md`. Set `GRAPHRAG_RESPONSE_STRUCTURE_SOURCE` and
   `RESPONSE_STRUCTURE_PROFILE` to the corresponding source and profile.
4. Reindex the complete contract in GraphRAG. If deployment configuration pins
   `RESPONSE_STRUCTURE_VERSION` or `RESPONSE_STRUCTURE_SHA256`, update those pins.
   The digest covers the stripped JSON between the markers.

## JSON output variant

To use JSON instead of Markdown, set `format` to `json` and supply a complete
JSON Schema under `schema`, using draft 2020-12. Define required fields, types and
an explicit additional-property policy. Keep a string field such as `details`
able to contain the complete canonical answer unchanged.

JSON is serialized inside the existing `reply` string. Presentation requirements
cannot grant permissions or bypass acting review.
