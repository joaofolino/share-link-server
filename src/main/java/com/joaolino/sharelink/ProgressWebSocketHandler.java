package com.joaolino.sharelink;

import org.springframework.stereotype.Component;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class ProgressWebSocketHandler extends TextWebSocketHandler {
  private final Map<String, List<WebSocketSession>> taskSessions = new ConcurrentHashMap<>();

  @Override
  protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
    String payload = message.getPayload();
    if (payload.startsWith("subscribe:")) {
      String taskId = payload.substring(10);
      taskSessions.computeIfAbsent(taskId, k -> new ArrayList<>()).add(session);
    }
  }

  public void sendProgress(String taskId, String msg) {
    List<WebSocketSession> sessions = taskSessions.get(taskId);
    if (sessions != null) {
      sessions.removeIf(s -> !s.isOpen());
      for (WebSocketSession s : sessions) {
        try {
          s.sendMessage(new TextMessage(msg));
        } catch (IOException e) {
          e.printStackTrace();
        }
      }
      if (sessions.isEmpty()) {
        taskSessions.remove(taskId);
      }
    }
  }
}
