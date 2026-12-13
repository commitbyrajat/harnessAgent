FROM python:3.12-slim

# Pin provider dependencies in requirements.txt; keep the image free of domain-specific spec files.
WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

# Writable state belongs to the unprivileged service account, rather than the application directory.
RUN useradd --create-home --uid 10001 mcp \
    && mkdir -p /data/service /data/state/fastmcp \
    && chown -R mcp:mcp /data
ENV FASTMCP_HOME=/data/state/fastmcp
USER mcp
EXPOSE 8002

# OAPI_SPEC_URL and OAPI_API_BASE_URL select the API at runtime; 8002 is the public MCP port.
CMD ["openapi-mcp", "serve", "--transport", "http", "--host", "0.0.0.0", "--port", "8002", "--http-path", "/mcp"]
