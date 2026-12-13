"""Check URL loading and MCP execution against the bundled employee mock fixture.

This is a fixture smoke test, not part of the generic Java agent. The operation
and response assertions must change if the sample OpenAPI document is replaced.
"""

import asyncio
import json
import os
import sys

from fastmcp import Client
import httpx


async def main():
    """Compare advertised operations with discovery, then exercise the sample's valid/invalid inputs."""
    endpoint = sys.argv[1] if len(sys.argv) > 1 else "http://127.0.0.1:8002/mcp"
    spec_response = httpx.get(os.environ["OAPI_SPEC_URL"])
    spec_response.raise_for_status()
    spec = spec_response.json()
    # Read operation names from the served document, so URL loading and tool import are checked together.
    advertised_operations = {
        operation["operationId"]
        for item in spec["paths"].values()
        for method, operation in item.items()
        if method in {"get", "post", "put", "patch", "delete", "head", "options", "trace"}
    }
    async with Client(endpoint) as client:
        tools = {tool.name: tool for tool in await client.list_tools()}
        assert advertised_operations <= tools.keys(), advertised_operations - tools.keys()

        # These calls intentionally target the bundled fixture; the runtime agent has no such name dependency.
        result = await client.call_tool(
            "listEmployees", {"page": 0, "size": 20}
        )
        response = result.structured_content
        assert isinstance(response["items"], list), response
        assert response["page"] >= 0 and response["size"] >= 1, response
        assert response["totalElements"] >= 0, response

        invalid = await client.call_tool(
            "listEmployees", {"size": 0}, raise_on_error=False
        )
        assert invalid.is_error, "Invalid page size should be rejected"

        print(f"PASS: fetched {spec['info']['title']} over HTTP, discovered all "
              f"{len(advertised_operations)} API tools, called listEmployees, rejected invalid input")
        print(json.dumps(response, indent=2))


if __name__ == "__main__":
    asyncio.run(main())
