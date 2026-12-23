package com.agent.io.response;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.State;
import java.util.Map;

/** Immutable delivered views alongside SDK-owned canonical messages; no agent_state overwrite. */
public final class ResponseViewStore {
  private static final String PREFIX = "response_structure_view:";
  private final AgentStateStore store;

  public ResponseViewStore(AgentStateStore store) {
    if (!store.supportsVersioning()) {
      throw new IllegalArgumentException("Response views require a versioned store");
    }
    this.store = store;
  }

  public record View(
      String messageId,
      String canonicalText,
      String deliveredText,
      String profile,
      String version,
      String source,
      String contract,
      String outcome)
      implements State {}

  public View find(RuntimeContext context, String messageId) {
    if (messageId == null) {
      return null;
    }
    return store
        .get(context.getUserId(), context.getSessionId(), PREFIX + messageId, View.class)
        .orElse(null);
  }

  public void save(
      RuntimeContext context,
      Msg canonical,
      Msg delivered,
      ResponseContract contract,
      String outcome) {
    String key = PREFIX + canonical.getId();
    var snapshot = store.getVersioned(context.getUserId(), context.getSessionId(), key, View.class);
    var view =
        new View(
            canonical.getId(),
            canonical.getTextContent(),
            delivered.getTextContent(),
            contract.profile(),
            contract.version(),
            contract.source(),
            contract.document(),
            outcome);
    if (view.equals(snapshot.value())) {
      return;
    }
    if (snapshot.value() != null
        || store.saveIfVersion(
                context.getUserId(), context.getSessionId(), key, view, snapshot.version())
            < 0) {
      throw new ResponseStructureException(
          "RESPONSE_VIEW_CONFLICT",
          "The delivered response view changed concurrently; the canonical action was not replayed.",
          true,
          Map.of("messageId", canonical.getId()),
          null);
    }
  }
}
