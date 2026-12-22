package cn.lhllhl.pixelisle.management.webscoket;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.json.JSONUtil;
import cn.lhllhl.pixelisle.management.webscoket.disruptor.PictureEditEventProducer;
import cn.lhllhl.pixelisle.management.webscoket.model.PictureEditActionEnum;
import cn.lhllhl.pixelisle.management.webscoket.model.PictureEditMessageTypeEnum;
import cn.lhllhl.pixelisle.management.webscoket.model.PictureEditRequestMessage;
import cn.lhllhl.pixelisle.management.webscoket.model.PictureEditResponseMessage;
import cn.lhllhl.pixelisle.model.entity.User;
import cn.lhllhl.pixelisle.service.UserService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.lang.NonNull;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 图片编辑处理器
 */
@Slf4j
@Component
public class PictureEditHandler extends TextWebSocketHandler {

    // 仅存于服务端的连接属性，不能从客户端消息读取。
    private static final String EDIT_TOKEN = "pictureEditToken";

    // 保存所有连接的会话，key: pictureId, value: 用户会话集合
    private final Map<Long, Set<WebSocketSession>> pictureSessions = new ConcurrentHashMap<>();


    @Autowired
    private  UserService userService;

    @Autowired
    private PictureEditEventProducer pictureEditEventProducer;

    @Autowired
    private PictureEditStateService pictureEditStateService;

    /**·····
     * 连接建立成功之后
     * @param session
     * @throws Exception
     */
    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {

        User user = (User)session.getAttributes().get("user");
        Long pictureId = (Long) session.getAttributes().get("pictureId");

        pictureSessions.compute(pictureId, (id, sessions) -> {
            if (sessions == null) sessions = ConcurrentHashMap.newKeySet();
            sessions.add(session);
            return sessions;
        });

        // ★ 阶段4：新用户同步 — 发送历史操作让新用户追上当前状态
        sendSyncData(session, pictureId);

        PictureEditResponseMessage pictureEditResponseMessage = new PictureEditResponseMessage();
        pictureEditResponseMessage.setType(PictureEditMessageTypeEnum.INFO.getValue());

        String msg=String.format("用户 %s 加入编辑",user.getUserName());
        pictureEditResponseMessage.setMessage(msg);
        pictureEditResponseMessage.setUser(userService.getUserVO(user));

        //也包括自己的广播
        broadcastToPicture(pictureId, pictureEditResponseMessage);

        super.afterConnectionEstablished(session);
    }

    /** 向新连接发送同步数据（服务端快照，一次发送） */
    private void sendSyncData(WebSocketSession session, Long pictureId) {
        try {
            String snapshot = pictureEditStateService.getSnapshotForSync(pictureId);
            if (snapshot == null) {
                // 无快照 → 直接结束同步
                PictureEditResponseMessage syncEnd = new PictureEditResponseMessage();
                syncEnd.setType(PictureEditMessageTypeEnum.SYNC_END.getValue());
                syncEnd.setMessage("同步完成（无历史）");
                syncEnd.setTimestamp(System.currentTimeMillis());
                sendToSession(session, syncEnd);
                return;
            }

            // SYNC_START
            PictureEditResponseMessage syncStart = new PictureEditResponseMessage();
            syncStart.setType(PictureEditMessageTypeEnum.SYNC_START.getValue());
            syncStart.setMessage("开始同步编辑状态");
            syncStart.setTimestamp(System.currentTimeMillis());
            sendToSession(session, syncStart);

            // 发送快照（type=SYNC_HISTORY，前端 applyRemoteEdit 处理）
            PictureEditResponseMessage snapMsg = new PictureEditResponseMessage();
            snapMsg.setType(PictureEditMessageTypeEnum.SYNC_HISTORY.getValue());
            snapMsg.setEditAction("SNAPSHOT");
            snapMsg.setObjectJSON(snapshot);
            snapMsg.setTimestamp(System.currentTimeMillis());
            sendToSession(session, snapMsg);

            // SYNC_END
            PictureEditResponseMessage syncEnd = new PictureEditResponseMessage();
            syncEnd.setType(PictureEditMessageTypeEnum.SYNC_END.getValue());
            syncEnd.setMessage("同步完成");
            syncEnd.setTimestamp(System.currentTimeMillis());
            sendToSession(session, syncEnd);
        } catch (Exception e) {
            log.error("Failed to send sync data for picture {}", pictureId, e);
        }
    }

    /** 发送消息给单个 WebSocket session */
    private void sendToSession(WebSocketSession session, PictureEditResponseMessage res) throws Exception {
        if (session.isOpen()) {
            String str = toJsonString(res);
            synchronized (session) {
                session.sendMessage(new TextMessage(str));
            }
        }
    }

    /** 序列化响应消息为 JSON（Long → String 防精度丢失） */
    private String toJsonString(PictureEditResponseMessage res) throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        SimpleModule module = new SimpleModule();
        module.addSerializer(Long.class, ToStringSerializer.instance);
        module.addSerializer(Long.TYPE, ToStringSerializer.instance);
        objectMapper.registerModule(module);
        return objectMapper.writeValueAsString(res);
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        // 将消息解析为 PictureEditMessage
        PictureEditRequestMessage pictureEditRequestMessage = JSONUtil.toBean(message.getPayload(), PictureEditRequestMessage.class);
        PictureEditMessageTypeEnum.valueOf(pictureEditRequestMessage.getType());

        // 从 Session 属性中获取公共参数
        Map<String, Object> attributes = session.getAttributes();
        User user = (User) attributes.get("user");
        Long pictureId = (Long) attributes.get("pictureId");

        pictureEditEventProducer.publishEvent(pictureEditRequestMessage, session, user, pictureId);
    }

    public String getEditToken(WebSocketSession session) {
        return (String) session.getAttributes().get(EDIT_TOKEN);
    }

    public void handleEnterEditMessage(WebSocketSession session, User user, Long pictureId) throws Exception {
        if (!session.isOpen()) return;
        String current = getEditToken(session);
        if (pictureEditStateService.isLockOwner(pictureId, current)) return;

        String token = pictureEditStateService.acquireLock(pictureId, user.getId());
        if (token == null) {
            rejectEdit(session, "图片正在其他窗口中编辑");
            return;
        }
        session.getAttributes().put(EDIT_TOKEN, token);
        PictureEditResponseMessage res = new PictureEditResponseMessage();
        res.setType(PictureEditMessageTypeEnum.ENTER_EDIT.getValue());
        res.setMessage(String.format("%s开始编辑图片", user.getUserName()));
        res.setUser(userService.getUserVO(user));
        broadcastToPicture(pictureId, res);
    }

    /** 编辑权失效时只重置当前连接，避免影响新的持有者。 */
    public void rejectEdit(WebSocketSession session, String message) throws Exception {
        if (session.getAttributes().remove(EDIT_TOKEN) != null) {
            PictureEditResponseMessage exit = new PictureEditResponseMessage();
            exit.setType(PictureEditMessageTypeEnum.EXIT_EDIT.getValue());
            sendToSession(session, exit);
        }
        PictureEditResponseMessage error = new PictureEditResponseMessage();
        error.setType(PictureEditMessageTypeEnum.ERROR.getValue());
        error.setMessage(message);
        sendToSession(session, error);
    }

    public void handleEditActionMessage(PictureEditRequestMessage req, WebSocketSession session,
                                        User user, Long pictureId) throws Exception {
        String editAction = req.getEditAction();
        PictureEditActionEnum actionEnum = PictureEditActionEnum.getEnumByValue(editAction);
        if (actionEnum == null) {
            return;
        }
        PictureEditResponseMessage res = new PictureEditResponseMessage();
        res.setType(PictureEditMessageTypeEnum.EDIT_ACTION.getValue());
        res.setMessage(String.format("%s执行%s", user.getUserName(), actionEnum.getText()));
        res.setEditAction(editAction);
        res.setUser(userService.getUserVO(user));
        broadcastToPicture(pictureId, res, session);
    }


    public void handleExitEditMessage(WebSocketSession session, User user, Long pictureId) throws Exception {
        String token = getEditToken(session);
        if (token == null) return;
        if (!pictureEditStateService.releaseLock(pictureId, token)) {
            rejectEdit(session, "编辑权已失效，请重新进入编辑");
            return;
        }
        session.getAttributes().remove(EDIT_TOKEN);
        PictureEditResponseMessage res = new PictureEditResponseMessage();
        res.setType(PictureEditMessageTypeEnum.EXIT_EDIT.getValue());
        res.setMessage(String.format("%s退出编辑图片", user.getUserName()));
        res.setUser(userService.getUserVO(user));
        broadcastToPicture(pictureId, res);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, @NonNull CloseStatus status) throws Exception {
        Map<String, Object> attributes = session.getAttributes();
        Long pictureId = (Long) attributes.get("pictureId");
        User user = (User) attributes.get("user");
        // 前端发送 SAVE_IMAGE 后立即关闭，释放锁也要排在已收消息之后。
        pictureEditEventProducer.publishDisconnect(session, user, pictureId);
    }

    public void handleDisconnect(WebSocketSession session, User user, Long pictureId) throws Exception {
        pictureSessions.computeIfPresent(pictureId, (id, sessions) -> {
            sessions.remove(session);
            return sessions.isEmpty() ? null : sessions;
        });
        handleExitEditMessage(session, user, pictureId);

        // 响应
        PictureEditResponseMessage pictureEditResponseMessage = new PictureEditResponseMessage();
        pictureEditResponseMessage.setType(PictureEditMessageTypeEnum.INFO.getValue());
        String message = String.format("%s离开编辑", user.getUserName());
        pictureEditResponseMessage.setMessage(message);
        pictureEditResponseMessage.setUser(userService.getUserVO(user));
        broadcastToPicture(pictureId, pictureEditResponseMessage);
    }


    /**
     * 广播消息，不包括自己
     * @param pictureId
     * @param pictureEditResponseMessage
     */
    private void broadcastToPicture(Long pictureId, PictureEditResponseMessage pictureEditResponseMessage,WebSocketSession excludeSession) throws Exception {

        Set<WebSocketSession> sessionSet = pictureSessions.get(pictureId);
        if(CollUtil.isNotEmpty(sessionSet)){

            String str = toJsonString(pictureEditResponseMessage);
            TextMessage textMessage = new TextMessage(str);

            for (WebSocketSession webSocketSession : sessionSet) {
                if(webSocketSession.isOpen()){

                    if(excludeSession != null && excludeSession.equals(webSocketSession)){
                        continue;
                    }
                    // ★ 同步发送：防止 TEXT_PARTIAL_WRITING 并发写异常
                    synchronized (webSocketSession) {
                        try {
                            webSocketSession.sendMessage(textMessage);
                        } catch (Exception e) {
                            log.error("Failed to send message to session {}: {}", webSocketSession.getId(), e.getMessage());
                        }
                    }
                }
            }

        }


    }

    /**
     * 广播给该图片的所有用户（公开方法，供 WorkHandler 调用）
     */
    public void broadcastToPictureExclude(Long pictureId, PictureEditResponseMessage pictureEditResponseMessage,
                                           WebSocketSession excludeSession) throws Exception {
        broadcastToPicture(pictureId, pictureEditResponseMessage, excludeSession);
    }

    /**
     * 广播给该图片的所有用户（不排除任何人）
     */
    private void broadcastToPicture(Long pictureId, PictureEditResponseMessage pictureEditResponseMessage) throws Exception {
        broadcastToPicture(pictureId, pictureEditResponseMessage, null);
    }

    /** 持锁者完成 HTTP 上传后，通知同图的所有在线连接。 */
    public void handleSaveImageMessage(PictureEditRequestMessage req, User user, Long pictureId) throws Exception {
        String pictureUrl = null;
        if (req.getParams() != null) {
            Object urlObj = req.getParams().get("pictureUrl");
            if (urlObj != null) pictureUrl = urlObj.toString();
        }

        PictureEditResponseMessage res = new PictureEditResponseMessage();
        res.setType(PictureEditMessageTypeEnum.SAVE_COMPLETE.getValue());
        String userName = user.getUserName();
        res.setMessage(String.format("%s 保存了图片", userName != null ? userName : "用户"));
        res.setUser(userService.getUserVO(user));
        res.setPictureUrl(pictureUrl);
        res.setTimestamp(System.currentTimeMillis());
        broadcastToPicture(pictureId, res);
    }
}
