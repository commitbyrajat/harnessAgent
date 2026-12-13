# Employee management journey

This guide demonstrates the employee domain through the generic HarnessAgent.
The contract is [employee-management-openapi.json](../employee-management-openapi.json).
The Java chat API remains generic; the connected MCP tools and indexed GraphRAG
instructions supply employee-specific behavior.

## Choose the execution mode

| Mode | What the journey demonstrates |
| --- | --- |
| Bundled Prism mock | OpenAPI loading, tool discovery, instruction hooks, input schema validation, and model/tool communication. Responses are examples or generated samples. |
| Stateful API implementing the contract | Creation, dependent-record lookup, updates, reporting relationships, attendance, leave decisions, and persisted state transitions. |

**The bundled mock does not persist employee changes.** A successful create does
not mean the next lookup can find that record. Generated IDs, relationships,
totals, and states can be inconsistent. PostgreSQL persists agent conversation
and memory; it does not make Prism store employee records. Use the mock for
individual request demonstrations. Use a stateful backend for the sequential
journey and read-back checks below. Stop dependent steps if a required record
cannot be resolved; do not invent IDs or bypass instruction checks.

## Start and configure the services

Run from the repository root. Configure `.env` with the existing LLM connection
and a PostgreSQL password; see [.env.example](../../.env.example). Do not put an
LLM key in chat messages or these curl requests.

For the bundled mock, select the employee spec and start Compose:

```sh
MOCK_OPENAPI_SPEC=./data/employee-management-openapi.json \
  docker compose up -d --build --wait
```

GraphRAG and the LLM gateway must be running separately. In `.env`, select the
employee instruction documents already indexed in GraphRAG:

```properties
MCP_SERVER_URL=http://localhost:8002/mcp
GRAPHRAG_ENABLED=true
GRAPHRAG_BASE_URL=http://127.0.0.1:8081
GRAPHRAG_SYSTEM_PROMPT_SOURCE=system-prompt.md
GRAPHRAG_DOMAIN_INSTRUCTIONS_SOURCE=domain-instructions.md
GRAPHRAG_TOOL_INSTRUCTIONS_SOURCE=tool-instructions.md
GRAPHRAG_BUSINESS_RULES_SOURCE=business-rules.md
GRAPHRAG_SECURITY_POLICIES_SOURCE=security-policies.md
GRAPHRAG_SKILLS_SOURCE=skills.md
```

These source names identify indexed documents; the agent does not open local
Markdown files. If your employee documents have different indexed names, use
those names instead.

For a stateful backend, point the adapter at its specification and API root:

```sh
OAPI_SPEC_URL=https://employee-api.example.com/openapi.json \
OAPI_API_BASE_URL=https://employee-api.example.com/api/v1 \
  docker compose up -d openapi-mcp
```

Replace both example URLs with reachable backend URLs. For a backend running on
the host, the adapter container may need `host.docker.internal` instead of
`localhost`. Restart the Java app after changing MCP tools so it rediscovers them.
Backend-specific connection/authentication settings, if needed, must be configured
in the integration; the bundled employee contract declares no authentication scheme.

Start the Java application in another terminal. The longer timeout accommodates
multiple model/tool steps in a journey turn; the application default is two minutes.

```sh
HARNESS_CALL_TIMEOUT=PT5M mvn spring-boot:run
```

| Service | Local URL |
| --- | --- |
| Agent chat | `http://localhost:8080/api/chat` |
| Agent Swagger UI | `http://localhost:8080/swagger-ui/index.html` |
| Employee mock API root | `http://localhost:4010` |
| Served employee OpenAPI document | `http://localhost:4010/openapi.json` |
| MCP endpoint | `http://localhost:8002/mcp` |
| GraphRAG Swagger UI | `http://127.0.0.1:8081/swagger-ui/index.html` |

The spec's `http://localhost:8080/api/v1` server URL is an example, not the
Compose mock address. The mock serves `/employees`, `/departments`, etc. directly
under port 4010. Port 8080 hosts the agent. Port 8002 accepts MCP protocol traffic;
send natural-language journey requests to the agent's `/api/chat` endpoint.

Check local documentation and spec availability:

```sh
curl --fail-with-body --silent --show-error http://localhost:8080/v3/api-docs
curl --fail-with-body --silent --show-error http://localhost:4010/openapi.json
```

## Prepare the shell and record IDs

Examples use a POSIX-compatible shell and curl with `--fail-with-body` support.
Set the agent address and one conversation identity in the terminal where you
will run the journey:

```sh
export AGENT_BASE_URL='http://localhost:8080'
export JOURNEY_USER_ID='employee-demo-user'
export JOURNEY_SESSION_ID='employee-journey-01'
```

Keep the same user/session values to preserve conversation context. They select
memory/conversation namespaces, not an authenticated HR identity. Use a new
session ID for a separate run. The employee ID returned by a tool is a different
identifier from `userId`.

Each chat request has exactly three fields: `userId`, `sessionId`, and `message`.
A response looks like:

```json
{
  "sessionId": "employee-journey-01",
  "reply": "The assistant's summary, returned IDs, results, or clarification question."
}
```

The `reply` is model-generated text, not the employee resource JSON. Do not
extract an employee ID with `jq .id` from this wrapper. Read the returned IDs
and set the corresponding shell variables after each creation. UUIDs are
server-generated; never substitute employee codes for path IDs. The `JSON`
heredocs below intentionally expand the shell variables inside JSON strings.

The sample names and emails are fictional. Codes and emails must be unique;
change the sample values for another run or deliberately reuse existing records
by their verified IDs. If a step returns a conflict or asks for clarification,
resolve it before continuing. Do not blindly retry an uncertain creation.

Dates are fixed sample values. Adjust them together for your scenario: joining
precedes the demonstrated attendance day; check-out follows check-in; leave end
is not before leave start. Timestamps below include the explicit `+05:30` offset.

## Journey through the agent

Run one step at a time. Requests describe the intended operation without assuming
an MCP tool prefix. The agent discovers the actual names, parameter schemas, and
available capabilities. It may ask for clarification instead of executing a tool.

### 1. Create the department

Create the organizational reference before creating employees. Expected tool operation: `createDepartment`.

```sh
curl --fail-with-body --silent --show-error --max-time 330 \
  "$AGENT_BASE_URL/api/chat" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON
{
  "userId": "$JOURNEY_USER_ID",
  "sessionId": "$JOURNEY_SESSION_ID",
  "message": "Create a department with code ENG-JOURNEY, name Engineering Journey, and description Sample engineering department for this walkthrough. Return the department ID. Do not change other records."
}
JSON
```

Copy its returned UUID before continuing:

```sh
export DEPARTMENT_ID='replace-with-returned-department-uuid'
```

### 2. Create the designation

The create contract requires `code`, `title`, and `grade`. Expected operation: `createDesignation`.

```sh
curl --fail-with-body --silent --show-error --max-time 330 \
  "$AGENT_BASE_URL/api/chat" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON
{
  "userId": "$JOURNEY_USER_ID",
  "sessionId": "$JOURNEY_SESSION_ID",
  "message": "Create a designation with code SE-JOURNEY, title Software Engineer, and grade G5. Return the designation ID. Do not change other records."
}
JSON
```

Copy its returned UUID:

```sh
export DESIGNATION_ID='replace-with-returned-designation-uuid'
```

### 3. Create a manager record

Use the real reference IDs captured above. Managers use the same employee creation contract. Expected operation: `createEmployee`.

```sh
curl --fail-with-body --silent --show-error --max-time 330 \
  "$AGENT_BASE_URL/api/chat" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON
{
  "userId": "$JOURNEY_USER_ID",
  "sessionId": "$JOURNEY_SESSION_ID",
  "message": "Create employee MGR-JOURNEY with firstName Alex, lastName Morgan, email alex.morgan.journey@example.com, departmentId $DEPARTMENT_ID, designationId $DESIGNATION_ID, and joiningDate 2027-01-04. Return the employee ID. Do not assign a manager or make other changes."
}
JSON
```

Copy this employee's UUID as the manager ID:

```sh
export MANAGER_ID='replace-with-returned-manager-uuid'
```

### 4. Onboard the employee

New employees start `ACTIVE`; manager assignment is a separate operation. Expected operation: `createEmployee`.

```sh
curl --fail-with-body --silent --show-error --max-time 330 \
  "$AGENT_BASE_URL/api/chat" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON
{
  "userId": "$JOURNEY_USER_ID",
  "sessionId": "$JOURNEY_SESSION_ID",
  "message": "Create employee EMP-JOURNEY with firstName Asha, lastName Rao, email asha.rao.journey@example.com, departmentId $DEPARTMENT_ID, designationId $DESIGNATION_ID, and joiningDate 2027-01-04. Return the employee ID and returned status. Do not assign a manager or make other changes."
}
JSON
```

Copy the returned UUID. It must differ from the manager UUID on a stateful backend:

```sh
export EMPLOYEE_ID='replace-with-returned-employee-uuid'
```

### 5. Assign the reporting manager

Use the dedicated manager endpoint. Self-reporting and cycles are invalid. Expected operation: `assignEmployeeManager`.

```sh
curl --fail-with-body --silent --show-error --max-time 330 \
  "$AGENT_BASE_URL/api/chat" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON
{
  "userId": "$JOURNEY_USER_ID",
  "sessionId": "$JOURNEY_SESSION_ID",
  "message": "Assign manager $MANAGER_ID to employee $EMPLOYEE_ID. Check for self-reporting and available reporting-chain conflicts. Return the resulting managerId. Do not update other fields."
}
JSON
```

### 6. Update an employee detail

PATCH only the intended field; employee codes and server-managed fields are not update inputs. Expected operation: `updateEmployee`.

```sh
curl --fail-with-body --silent --show-error --max-time 330 \
  "$AGENT_BASE_URL/api/chat" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON
{
  "userId": "$JOURNEY_USER_ID",
  "sessionId": "$JOURNEY_SESSION_ID",
  "message": "Update employee $EMPLOYEE_ID so lastName is Verma. Send only lastName in the detail update; keep the employee code, first name, email, department, designation, manager, and status unchanged. Return the updated record ID and last name."
}
JSON
```

### 7. Verify reporting and employee details

Expected operations: `getEmployee` and `listDirectReports`. This step performs reads only.

```sh
curl --fail-with-body --silent --show-error --max-time 330 \
  "$AGENT_BASE_URL/api/chat" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON
{
  "userId": "$JOURNEY_USER_ID",
  "sessionId": "$JOURNEY_SESSION_ID",
  "message": "Retrieve employee $EMPLOYEE_ID and list direct reports of manager $MANAGER_ID, page 0 with size 20. Check whether the returned employee has lastName Verma and managerId $MANAGER_ID. Report only what the API returns, including pagination and any inconsistencies. Do not make changes."
}
JSON
```

### 8. Check in

The employee must be active and have no open attendance session. Expected operation: `checkInEmployee`.

```sh
curl --fail-with-body --silent --show-error --max-time 330 \
  "$AGENT_BASE_URL/api/chat" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON
{
  "userId": "$JOURNEY_USER_ID",
  "sessionId": "$JOURNEY_SESSION_ID",
  "message": "Check in employee $EMPLOYEE_ID at 2027-01-05T09:00:00+05:30. Check the active status and available open attendance records first. Return the attendance ID and returned state. Do not create another session if one is already open."
}
JSON
```

Copy the returned attendance UUID:

```sh
export ATTENDANCE_ID='replace-with-returned-attendance-uuid'
```

### 9. Check out

Check-out must be later than check-in. Expected operation: `checkOutEmployee`.

```sh
curl --fail-with-body --silent --show-error --max-time 330 \
  "$AGENT_BASE_URL/api/chat" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON
{
  "userId": "$JOURNEY_USER_ID",
  "sessionId": "$JOURNEY_SESSION_ID",
  "message": "Check out attendance record $ATTENDANCE_ID at 2027-01-05T18:00:00+05:30. Return the attendance ID, check-in and check-out timestamps, and returned state. Do not modify any other attendance record."
}
JSON
```

### 10. Request annual leave

Supply all required fields and avoid overlapping pending/approved requests. Expected operation: `createLeave`.

```sh
curl --fail-with-body --silent --show-error --max-time 330 \
  "$AGENT_BASE_URL/api/chat" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON
{
  "userId": "$JOURNEY_USER_ID",
  "sessionId": "$JOURNEY_SESSION_ID",
  "message": "For employee $EMPLOYEE_ID request ANNUAL leave from 2027-02-10 through 2027-02-12 inclusive, with reason Planned personal leave. Check available pending or approved requests for overlap before submitting. Return the leave ID and returned status. Do not approve leave or change employment status."
}
JSON
```

Copy the returned leave UUID:

```sh
export LEAVE_ID='replace-with-returned-leave-uuid'
```

### 11. Approve the leave request

A pending request may become `APPROVED`. A decision requires a nonempty reason. Expected operation: `decideLeave`.

```sh
curl --fail-with-body --silent --show-error --max-time 330 \
  "$AGENT_BASE_URL/api/chat" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON
{
  "userId": "$JOURNEY_USER_ID",
  "sessionId": "$JOURNEY_SESSION_ID",
  "message": "Approve leave request $LEAVE_ID with decision APPROVED and reason Coverage arranged for the requested dates. Check the current leave state first. Return the leave ID and returned decision state. Do not change the employee employment status or attendance."
}
JSON
```

### 12. Inspect leave and attendance

Expected operations: `getLeave`, `listLeaves`, `getAttendance`, and/or `listAttendance`, as needed. Attendance date filters use inclusive UTC check-in dates.

```sh
curl --fail-with-body --silent --show-error --max-time 330 \
  "$AGENT_BASE_URL/api/chat" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON
{
  "userId": "$JOURNEY_USER_ID",
  "sessionId": "$JOURNEY_SESSION_ID",
  "message": "Retrieve leave $LEAVE_ID and attendance $ATTENDANCE_ID for employee $EMPLOYEE_ID. List that employee's APPROVED leave requests, page 0 size 20, and attendance fromDate 2027-01-05 toDate 2027-01-05, page 0 size 20. Report returned states, timestamps, pagination, and inconsistencies. Do not make changes."
}
JSON
```

### 13. Demonstrate an explicit status transition

This is an immediate status change, not scheduling for the leave dates. Leave approval does not implicitly update employment status. Expected operation: `updateEmploymentStatus`.

```sh
curl --fail-with-body --silent --show-error --max-time 330 \
  "$AGENT_BASE_URL/api/chat" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON
{
  "userId": "$JOURNEY_USER_ID",
  "sessionId": "$JOURNEY_SESSION_ID",
  "message": "For this explicit status-transition demonstration, change employee $EMPLOYEE_ID from its current eligible state to ON_LEAVE with reason Demonstration of an explicitly requested status transition. This change is requested now, not scheduled for a future date. Return the resulting status."
}
JSON
```

### 14. Restore active status

Restore `ACTIVE` before any additional attendance demonstration. Expected operation: `updateEmploymentStatus`.

```sh
curl --fail-with-body --silent --show-error --max-time 330 \
  "$AGENT_BASE_URL/api/chat" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON
{
  "userId": "$JOURNEY_USER_ID",
  "sessionId": "$JOURNEY_SESSION_ID",
  "message": "Change employee $EMPLOYEE_ID to ACTIVE with reason Status-transition demonstration completed. Check the current state first and return the resulting status. Do not change leave or attendance records."
}
JSON
```

### 15. Remove the manager assignment

`managerId: null` is allowed by the dedicated assignment schema. It does not make null valid in employee detail PATCH requests. Expected operation: `assignEmployeeManager`.

```sh
curl --fail-with-body --silent --show-error --max-time 330 \
  "$AGENT_BASE_URL/api/chat" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON
{
  "userId": "$JOURNEY_USER_ID",
  "sessionId": "$JOURNEY_SESSION_ID",
  "message": "Remove the manager assignment from employee $EMPLOYEE_ID using the dedicated manager operation with managerId null. Return the resulting assignment. Do not change other employee fields."
}
JSON
```

### 16. Deactivate the employee

Employee DELETE means deactivation to `INACTIVE`, with history retained. It is not permanent deletion. Expected operation: `deleteEmployee`.

```sh
curl --fail-with-body --silent --show-error --max-time 330 \
  "$AGENT_BASE_URL/api/chat" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON
{
  "userId": "$JOURNEY_USER_ID",
  "sessionId": "$JOURNEY_SESSION_ID",
  "message": "Deactivate employee $EMPLOYEE_ID using the employee deactivation operation. This is not a request for permanent deletion. Do not delete leave, attendance, department, designation, or manager records. Report the actual tool result."
}
JSON
```

### 17. Read back and summarize

Expected read operation: `getEmployee`. A stateful backend should retain the employee with `INACTIVE` status. Mock output is not proof of persistence.

```sh
curl --fail-with-body --silent --show-error --max-time 330 \
  "$AGENT_BASE_URL/api/chat" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON
{
  "userId": "$JOURNEY_USER_ID",
  "sessionId": "$JOURNEY_SESSION_ID",
  "message": "Retrieve employee $EMPLOYEE_ID and report its returned status. Summarize this session's onboarding, manager assignment/removal, detail update, attendance, leave decision, and deactivation. Distinguish observed tool responses from persisted state and flag mock inconsistencies. Make no further changes."
}
JSON
```

## Optional branches

### Terminate instead of deactivate

Use this as an alternative to step 16 when final termination is the intended
business action. `TERMINATED` is final in the contract. Do not subsequently try
to restore `ACTIVE`, set `INACTIVE`, or resume the ordinary walkthrough for that
employee.

### Terminate employment

Expected operation: `updateEmploymentStatus`.

```sh
curl --fail-with-body --silent --show-error --max-time 330 \
  "$AGENT_BASE_URL/api/chat" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON
{
  "userId": "$JOURNEY_USER_ID",
  "sessionId": "$JOURNEY_SESSION_ID",
  "message": "Change employee $EMPLOYEE_ID to TERMINATED with reason Employment ended as requested for this demonstration. Check its current state first. Return the resulting state and do not attempt any subsequent status transition or record deletion."
}
JSON
```

### Other leave decisions

For a currently `PENDING` leave request, replace the decision in step 11 with
`REJECTED` or `CANCELLED` and provide a reason. An `APPROVED` request may be
cancelled before its start date. Do not approve a cancelled/rejected request;
other transitions conflict. Repeating the current decision is allowed by the contract.

### Organization cleanup

Deactivating an employee keeps its department/designation references. Therefore,
do not expect deletion of those referenced organizational records to succeed.
The department/designation DELETE endpoints may return `409`. Deleting or
reassigning other employees is not part of this walkthrough. Unreferenced,
separately created demonstration records can be removed through their dedicated
operations when deliberately requested.

## Direct employee API curls for troubleshooting

These requests bypass the agent, LLM, GraphRAG, and MCP. They help distinguish
backend/contract problems from agent orchestration problems. Use the IDs captured
above against the same backend; do not mix mock IDs with a stateful backend.
For the mock, use the following root. For a stateful service, replace it with its
actual API root, including any `/api/v1` prefix it requires.

```sh
export EMPLOYEE_API_BASE_URL='http://localhost:4010'
```

### List/filter and read records

Use `--get --data-urlencode` so search terms, commas, and timestamps are encoded
as query values. Pagination starts at zero and list page size is 1 through 100.
`listEmployees` supports `search`, not an exact `employeeCode` query parameter.

```sh
curl --fail-with-body --silent --show-error --get \
  "$EMPLOYEE_API_BASE_URL/employees" \
  --data-urlencode 'search=EMP-JOURNEY' \
  --data-urlencode "departmentId=$DEPARTMENT_ID" \
  --data-urlencode 'page=0' \
  --data-urlencode 'size=20' \
  --data-urlencode 'sort=createdAt,desc'

curl --fail-with-body --silent --show-error \
  "$EMPLOYEE_API_BASE_URL/employees/$EMPLOYEE_ID"

curl --fail-with-body --silent --show-error --get \
  "$EMPLOYEE_API_BASE_URL/employees/$MANAGER_ID/direct-reports" \
  --data-urlencode 'page=0' --data-urlencode 'size=20'
```

### Create a department directly

Use an unused code. An actual backend returns HTTP `201` with its resource ID.
This creates a separate record from the agent journey's department.

```sh
curl --fail-with-body --silent --show-error \
  "$EMPLOYEE_API_BASE_URL/departments" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<'JSON'
{
  "code": "DIRECT-DEMO",
  "name": "Direct API Demo",
  "description": "Separate record for a direct REST connectivity check"
}
JSON
```

### Update a detail or remove the manager directly

These are alternatives to the corresponding agent actions, not additional
mandatory journey steps. PATCH must contain only supported, intended changes.

```sh
curl --fail-with-body --silent --show-error -X PATCH \
  "$EMPLOYEE_API_BASE_URL/employees/$EMPLOYEE_ID" \
  -H 'Content-Type: application/json' \
  --data-binary '{"lastName":"Verma"}'

curl --fail-with-body --silent --show-error -X PUT \
  "$EMPLOYEE_API_BASE_URL/employees/$EMPLOYEE_ID/manager" \
  -H 'Content-Type: application/json' \
  --data-binary '{"managerId":null}'
```

### Read leave and attendance directly

```sh
curl --fail-with-body --silent --show-error \
  "$EMPLOYEE_API_BASE_URL/leaves/$LEAVE_ID"

curl --fail-with-body --silent --show-error --get \
  "$EMPLOYEE_API_BASE_URL/leaves" \
  --data-urlencode "employeeId=$EMPLOYEE_ID" \
  --data-urlencode 'status=APPROVED' \
  --data-urlencode 'page=0' --data-urlencode 'size=20'

curl --fail-with-body --silent --show-error \
  "$EMPLOYEE_API_BASE_URL/attendance/$ATTENDANCE_ID"

curl --fail-with-body --silent --show-error --get \
  "$EMPLOYEE_API_BASE_URL/attendance" \
  --data-urlencode "employeeId=$EMPLOYEE_ID" \
  --data-urlencode 'fromDate=2027-01-05' \
  --data-urlencode 'toDate=2027-01-05' \
  --data-urlencode 'page=0' --data-urlencode 'size=20'
```

### Deactivate directly

This is the direct alternative to step 16. The contract returns `204` with no
response body. Add `-i` to see the HTTP status, then GET the employee to inspect
its state on a stateful backend.

```sh
curl --fail-with-body --silent --show-error -i -X DELETE \
  "$EMPLOYEE_API_BASE_URL/employees/$EMPLOYEE_ID"
```

## Operation reference

MCP prefixes are configurable. These are OpenAPI operation IDs, not fixed
full MCP names; the default connection commonly exposes `api__<operationId>`.

| Area | Operations and REST routes |
| --- | --- |
| Employees | `listEmployees` → GET `/employees`; `createEmployee` → POST `/employees`; `getEmployee` → GET `/employees/{employeeId}`; `updateEmployee` → PATCH the same path; `deleteEmployee` → DELETE the same path (deactivate). |
| Departments | `listDepartments` / `createDepartment` → GET / POST `/departments`; `getDepartment` / `updateDepartment` / `deleteDepartment` → GET / PATCH / DELETE `/departments/{departmentId}`. |
| Designations | `listDesignations` / `createDesignation` → GET / POST `/designations`; `getDesignation` / `updateDesignation` / `deleteDesignation` → GET / PATCH / DELETE `/designations/{designationId}`. |
| Reporting | `assignEmployeeManager` → PUT `/employees/{employeeId}/manager`; `listDirectReports` → GET `/employees/{employeeId}/direct-reports`. |
| Employment state | `updateEmploymentStatus` → PUT `/employees/{employeeId}/status`, requiring `status` and `reason`. |
| Leave | `createLeave` / `listLeaves` → POST / GET `/leaves`; `getLeave` → GET `/leaves/{leaveId}`; `decideLeave` → PUT `/leaves/{leaveId}/decision`, requiring `decision` and `reason`. |
| Attendance | `checkInEmployee` → POST `/attendance/check-in`; `checkOutEmployee` → PUT `/attendance/{attendanceId}/check-out`; `getAttendance` → GET `/attendance/{attendanceId}`; `listAttendance` → GET `/attendance`. |

## Interpret results and errors

| Interface/result | Interpretation |
| --- | --- |
| Agent HTTP `200` | A conversation turn completed. Read `reply`: it may contain successful results, a clarification question, or a reported backend failure. It does not prove every proposed operation succeeded. |
| Agent HTTP `400` | Invalid chat JSON, blank message, missing session ID, or invalid identifiers/lengths. |
| Agent HTTP `422` | The model-based acting review rejected a proposed batch against retrieved guidance; that batch was not dispatched. Earlier batches may have completed. |
| Agent HTTP `502` | No agent reply or a failed/invalid review decision. An unreviewed batch does not execute. |
| Agent HTTP `503` | Required GraphRAG guidance was missing, invalid, unavailable, or too large. The affected stage stopped. |
| Agent HTTP `500` or curl timeout | Inspect application logs and configured timeouts. Check state before retrying a mutation whose outcome is uncertain. |
| Direct API `400` | Invalid input according to the backend/schema. |
| Direct API `404` | A referenced employee, organization, leave, or attendance record was not found. |
| Direct API `409` | Uniqueness, references, state-transition, overlap, reporting-cycle, or attendance conflict on an enforcing backend. |

Backend failures reached through tools can be explained in an HTTP `200` agent
reply; they are not necessarily returned as the agent endpoint's HTTP status.
Prism can validate input schemas but does not establish stateful business-rule
correctness, reference existence, or persistent mutations.

Memory lifecycle logs are enabled independently of full payload logging. Look for
`Compaction triggered`, `Compaction complete`, `Memory flush completed`, and
`Memory flush skipped`. Compaction follows its configured thresholds; background
flush completion may appear after the HTTP reply. These lifecycle entries do not
dump memory or conversation text.

The application logs category/hook/session descriptions, indexed-source summaries,
the combined acting-review outcome, and dispatched tool names/argument field names.
Correlate these with `JOURNEY_SESSION_ID`. By default, argument values and instruction
bodies are omitted. Set `HARNESS_MIDDLEWARE_LOG_PAYLOADS=true` in `.env` and restart
the Java app to log exact instructions, input/output messages, review decisions,
and tool argument/result content. Filter `direction=graphragRequest` for the exact
query/options sent to GraphRAG and `direction=graphragResponse` for its raw HTTP
response before source filtering. Reasoning logs show tool counts instead of
repeating all discovered schemas. Full payloads may contain personal data; set
the flag back to `false` and restart to return to brief logs. A permission setting or a successful review is not
proof of caller identity or backend authorization.

A minimal chat-validation check, independent of employee business rules:

```sh
curl --silent --show-error -i \
  "$AGENT_BASE_URL/api/chat" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON
{
  "userId": "$JOURNEY_USER_ID",
  "sessionId": "$JOURNEY_SESSION_ID",
  "message": ""
}
JSON
```

Expect HTTP `400` for the blank message. Do not expect the model or employee tools
to run for that invalid chat request.
