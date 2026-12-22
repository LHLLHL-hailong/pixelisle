package cn.lhllhl.pixelisle.management.webscoket.disruptor;

import cn.lhllhl.pixelisle.management.webscoket.model.PictureEditRequestMessage;
import cn.lhllhl.pixelisle.model.entity.User;
import lombok.Data;
import org.springframework.web.socket.WebSocketSession;

/**
 * 图片编辑事件
 */
@Data
public class PictureEditEvent {

    /**
     * 消息
     */
    private PictureEditRequestMessage pictureEditRequestMessage;

    /**
     * 当前用户的 session
     */
    private WebSocketSession session;

    /**
     * 当前用户
     */
    private User user;

    /**
     * 图片 id
     */
    private Long pictureId;

    /** 只由服务端产生，和此前的编辑消息按序消费。 */
    private boolean disconnect;

}
