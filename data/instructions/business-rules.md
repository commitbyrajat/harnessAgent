# Business rules

Source: `data/employee-management-openapi.json` only. These rules describe the
sample employee API, not additional organizational HR policies. Use the live
schema and backend validation; explain contradictions instead of guessing.

## Inputs, identifiers, and pagination

- Supply required fields and valid UUIDs, email addresses, ISO dates, and timestamps
  with the required offset. Ask for a timezone when it affects a requested time.
- Referenced records must exist. Business codes are unique and immutable; work
  email addresses are unique. Do not invent IDs for referenced resources.
- List pages start at zero. Respect each operation's page-size bounds; the contract
  uses default size 20 and allows values from 1 through 100.
- Employee, department, and designation list filters combine with AND. Their
  documented default order is createdAt descending, then ID ascending.
- A generated sample is not evidence that a reference or state transition persisted.

## Employees, departments, and designations

- Employee creation requires employeeCode, firstName, lastName, email, departmentId,
  designationId, and joiningDate. New employees start ACTIVE without a manager.
- Department creation requires code and name; description is optional. Designation
  creation requires code, title, and grade.
- Employee detail updates permit firstName, lastName, email, departmentId,
  designationId, and joiningDate. Department updates permit name and description;
  designation updates permit title and grade.
- PATCH changes supplied fields only; omitted fields remain unchanged. Do not send
  null values or include codes or server-managed fields as update inputs.
- Employee DELETE sets status to INACTIVE and retains historical records. Repeated
  deactivation succeeds. It is not permanent record deletion.
- Departments and designations may be deleted only when no employee references them;
  otherwise the API returns a conflict. Do not remove references without a request.

## Reporting relationships and employment status

- A manager must exist and cannot be the employee themself. Reporting relationships
  cannot form a cycle. Explicit managerId: null removes a manager assignment.
- Employment states are ACTIVE, ON_LEAVE, INACTIVE, and TERMINATED. TERMINATED is
  final; the other states may transition among themselves or to TERMINATED.
- Repeating the current employment status is allowed. A status update requires
  the target status and a non-empty reason.

## Leave

- Creating leave requires employeeId, type, startDate, endDate, and reason.
  Leave types are ANNUAL, SICK, UNPAID, and OTHER; new requests start PENDING.
- End date cannot precede start date. Pending or approved leave for the same
  employee cannot overlap.
- PENDING may become APPROVED, REJECTED, or CANCELLED. APPROVED may become CANCELLED
  before its start date. Other transitions conflict; repeating a decision is allowed.
- A decision requires a supported decision and a non-empty reason. Do not infer
  entitlement, accrual, holidays, or automatic employment-status changes.

## Attendance

- Check-in requires an active employee without an open attendance session. Supply
  employeeId and an offset-bearing checkInAt timestamp.
- Check-out requires the attendance ID and checkOutAt. Check-out must be later
  than check-in. Repeating the same timestamp succeeds; a different timestamp
  for an already closed session conflicts.
- Attendance list date ranges include both boundaries and use UTC check-in dates.
  Reject a reversed range rather than silently swapping its ends.
