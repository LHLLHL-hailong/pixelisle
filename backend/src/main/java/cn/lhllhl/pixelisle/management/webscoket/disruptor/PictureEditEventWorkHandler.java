package cn.lhllhl.pixelisle.management.webscoket.disruptor;

import cn.hutool.json.JSONUtil;

import cn.lhllhl.pixelisle.management.webscoket.PictureEditHandler;
import cn.lhllhl.pixelisle.management.webscoket.PictureEditStateService;
import cn.lhllhl.pixelisle.management.webscoket.model.PictureEditMessageTypeEnum;
import cn.lhllhl.pixelisle.management.webscoket.model.PictureEditRequestMessage;
import cn.lhllhl.pixelisle.management.webscoket.model.PictureEditResponseMessage;
import cn.lhllhl.pixelisle.model.entity.User;
import cn.lhllhl.pixelisle.service.UserService;
import com.lmax.disruptor.WorkHandler;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import javax.annotation.Resource;

@Slf4j
@Component
public class PictureEditEventWorkHandler implements WorkHandler<PictureEditEvent> {

    @Resource
    @Lazy
    private PictureEditHandler pictureEditHandler;

    @Resource
    private UserService userService;

    @Resource
    private PictureEditStateService pictureEditStateService;

    @Override
    public void onEvent(PictureEditEvent event) throws Exception {
        PictureEditRequestMessage req = event.getPictureEditRequestMessage();
        WebSocketSession session = event.getSession();
        User user = event.getUser();
        Long pictureId = event.getPictureId();

        if (event.isDisconnect()) {
            pictureEditHandler.handleDisconnect(session, user, pictureId);
            return;
        }

        PictureEditMessageTypeEnum msgType = PictureEditMessageTypeEnum.valueOf(req.getType());
        String token = pictureEditHandler.getEditToken(session);
        switch (msgType) {
            case ENTER_EDIT:
                pictureEditHandler.handleEnterEditMessage(session, user, pictureId);
                return;
            case EXIT_EDIT:
                pictureEditHandler.handleExitEditMessage(session, user, pictureId);
                return;
            case PING:
                // 旁观者也能收到 PONG，但不会给编辑者续期。
                if (token != null && !pictureEditStateService.heartbeat(pictureId, token)) {
                    pictureEditHandler.rejectEdit(session, "编辑权已失效，请重新进入编辑");
                }
                sendToSession(session, buildResponse(PictureEditMessageTypeEnum.PONG, user, "pong"));
                return;

            // 快照修改在 Redis 内校验令牌，只有写入成功才广播。
            case OBJECT_MODIFIED:
            case OBJECT_ADDED:
            case OBJECT_REMOVED:
            case CROP_CHANGE:
                if (pictureEditStateService.updateSnapshotIfOwner(pictureId, token, req)) {
                    broadcastToPicture(pictureId, session, user, msgType, req);
                    return;
                }
                break;
            case SAVE_IMAGE:
                if (pictureEditStateService.deleteSnapshotIfOwner(pictureId, token)) {
                    pictureEditHandler.handleSaveImageMessage(req, user, pictureId);
                    return;
                }
                break;

            // 纯广播也要核对当前连接是否持锁。
            case EDIT_ACTION:
            case OBJECT_MOVING:
            case OBJECT_SCALING:
            case OBJECT_ROTATING:
            case CANVAS_ZOOM:
            case CANVAS_PAN:
            case OBJECT_SELECTED:
            case OBJECT_DESELECTED:
                if (pictureEditStateService.isLockOwner(pictureId, token)) {
                    if (msgType == PictureEditMessageTypeEnum.EDIT_ACTION) {
                        pictureEditHandler.handleEditActionMessage(req, session, user, pictureId);
                    } else {
                        broadcastToPicture(pictureId, session, user, msgType, req);
                    }
                    return;
                }
                break;

            default:
                sendToSession(session, buildResponse(PictureEditMessageTypeEnum.ERROR, user, "消息类型错误"));
                return;
        }
        pictureEditHandler.rejectEdit(session, "当前连接没有编辑权，请重新进入编辑");
    }

    /** 广播给同图的其他连接 */
    private void broadcastToPicture(Long pictureId, WebSocketSession excludeSession,
                                     User user, PictureEditMessageTypeEnum type,
                                     PictureEditRequestMessage req) throws Exception {
        PictureEditResponseMessage res = new PictureEditResponseMessage();
        res.setType(type.getValue());
        res.setEditAction(req.getEditAction());
        res.setTargetId(req.getTargetId());
        res.setParams(req.getParams());
        res.setCropParams(req.getCropParams());
        res.setObjectJSON(req.getObjectJSON());
        res.setTimestamp(System.currentTimeMillis());
        res.setUser(userService.getUserVO(user));

        pictureEditHandler.broadcastToPictureExclude(pictureId, res, excludeSession);
    }

    private void sendToSession(WebSocketSession session, PictureEditResponseMessage res) {
        try {
            if (session.isOpen()) {
                synchronized (session) {
                    session.sendMessage(new TextMessage(JSONUtil.toJsonStr(res)));
                }
            }
        } catch (Exception e) {
            log.error("Failed to send message to session", e);
        }
    }

    private PictureEditResponseMessage buildResponse(PictureEditMessageTypeEnum type, User user, String message) {
        PictureEditResponseMessage res = new PictureEditResponseMessage();
        res.setType(type.getValue());
        res.setMessage(message);
        res.setUser(userService.getUserVO(user));
        res.setTimestamp(System.currentTimeMillis());
        return res;
    }
}
