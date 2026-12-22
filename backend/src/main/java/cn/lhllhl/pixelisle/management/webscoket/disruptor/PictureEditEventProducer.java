package cn.lhllhl.pixelisle.management.webscoket.disruptor;

import cn.lhllhl.pixelisle.management.webscoket.model.PictureEditRequestMessage;
import cn.lhllhl.pixelisle.model.entity.User;
import com.lmax.disruptor.dsl.Disruptor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketSession;

import javax.annotation.PreDestroy;
import javax.annotation.Resource;

@Component
@Slf4j
public class PictureEditEventProducer {

    @Resource
    Disruptor<PictureEditEvent> pictureEditEventDisruptor;

    public void publishEvent(PictureEditRequestMessage pictureEditRequestMessage, WebSocketSession session, User user, Long pictureId) {
        publish(pictureEditRequestMessage, session, user, pictureId, false);
    }

    public void publishDisconnect(WebSocketSession session, User user, Long pictureId) {
        publish(null, session, user, pictureId, true);
    }

    private void publish(PictureEditRequestMessage request, WebSocketSession session,
                         User user, Long pictureId, boolean disconnect) {
        pictureEditEventDisruptor.getRingBuffer().publishEvent((event, sequence) -> {
            event.setDisconnect(disconnect);
            event.setSession(session);
            event.setPictureEditRequestMessage(request);
            event.setUser(user);
            event.setPictureId(pictureId);
        });
    }

    /**
     * 优雅停机
     */
    @PreDestroy
    public void close() {
        pictureEditEventDisruptor.shutdown();
    }
}
