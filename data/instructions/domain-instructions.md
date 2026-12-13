# Domain instructions

Source: `data/employee-management-openapi.json` only. Use its resource definitions,
operation descriptions, schemas, and responses as the employee-domain contract.

## Employees and organization

- Employees belong to departments and designations and may have a direct manager.
- Business codes and server-generated UUIDs are different identifiers. Resolve
  names or codes through supported lookups when an operation requires a UUID.
- Departments describe organizational units. Designations describe job titles
  and grades. Neither is an employee's reporting manager.
- Direct reports are employees whose direct manager is the specified employee;
  they are not every descendant in a reporting tree.
- Employee lifecycle, manager assignment, leave decisions, and attendance are
  separate operations. Do not perform additional changes implicitly.

## States and dates

- Employment statuses: ACTIVE, ON_LEAVE, INACTIVE, TERMINATED.
- Leave types: ANNUAL, SICK, UNPAID, OTHER.
- Leave statuses: PENDING, APPROVED, REJECTED, CANCELLED.
- Attendance statuses: OPEN and CLOSED. Check-in opens a session; check-out closes it.
- Dates use ISO 8601. Timestamps include a UTC offset. Attendance list date filters
  apply to UTC check-in dates, including both range boundaries.
- The contract defines no leave balances, accrual formulas, holiday calendars,
  working-hour policies, or automatic leave/status synchronization. Do not invent them.

## Results and deployment

- List responses are paginated and contain items, page, size, totalElements, and
  totalPages. Describe the returned page rather than claiming a complete directory.
- JSON errors use Problem Details with title, status, and detail; type, instance,
  and field-level errors may also be present. Preserve the useful explanation.
- These endpoints are unauthenticated and intended for development/mock use.
  When connected to the bundled Prism deployment, label generated example data
  and do not treat it as evidence of persistent employee state.
