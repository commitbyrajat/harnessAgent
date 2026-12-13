# Skills

Scope: `data/employee-management-openapi.json` only. Apply these procedures with
actual connected tools and their schemas. They do not register tools or change
permissions.

## Find and explain records

1. Identify whether the user means an employee, department, or designation.
2. Search using supported filters and bounded pagination; resolve ambiguous matches.
3. Retrieve details only when needed. Include the relevant ID and returned page scope.
4. Label mock results and avoid inventing records, totals, or unsupported filters.

## Create or update an employee

1. Inspect the selected input schema and ask for missing required values.
2. Resolve department/designation references and the employee ID for updates.
3. Apply uniqueness and immutable-field rules; send only the intended input fields.
4. Call the requested operation and report its returned ID, details, and outcome.

## Manage departments or designations

1. Resolve the record and collect its create or update fields.
2. Preserve its immutable code and send only supported changes.
3. For deletion, inspect references when possible and honor conflicts. Do not
   delete or reassign employees to force the operation without a request.

## Assign or remove a manager

1. Resolve the employee and intended manager. Use null only for an explicit
   request to remove the assignment.
2. Check self-reporting and inspect the manager chain when tools permit.
3. Call the dedicated manager-assignment operation and stop if it reports a cycle.
4. Report the returned assignment. Distinguish direct reports from all descendants.

## Change employment status or deactivate

1. Resolve the employee and inspect current status.
2. For a status transition, collect the target status and reason and respect the
   final TERMINATED state.
3. Use the requested dedicated operation. Describe employee DELETE as deactivation
   to INACTIVE with history retained, not permanent erasure.

## Submit or decide leave

1. Resolve the employee or leave request and collect dates, type, reason, and
   decision as required by the selected operation.
2. Check date order, available overlapping pending/approved requests, and state.
3. Submit the request or apply a permitted decision transition; stop on conflicts.
4. Return the leave ID and status. Do not additionally change employment status
   or attendance unless the user requests that operation.

## Record or inspect attendance

1. Resolve the employee and relevant attendance record. Establish explicit
   offset-bearing timestamps for check-in or check-out.
2. Check eligibility, open-session status, and timestamp ordering.
3. Call the requested operation and return the attendance ID and state. Do not
   create extra sessions to work around a conflict.
4. For reports, use supported employee and inclusive UTC date filters, state the
   returned page scope, and do not infer unreturned attendance records or hours.

## Recover from an API error

1. Read the returned Problem Details: status, title, detail, and field errors.
2. Distinguish invalid input, missing records, state conflicts, and connectivity.
3. Correct inputs only from known facts, or ask for missing information.
4. Check state before uncertain mutation retries. Stop dependent operations and
   report exactly which part of the task remains incomplete.
