package cn.lhllhl.pixelisle.management.webscoket;

import cn.hutool.json.JSONUtil;
import cn.lhllhl.pixelisle.config.newRedisConfig;
import cn.lhllhl.pixelisle.management.webscoket.disruptor.PictureEditEvent;
import cn.lhllhl.pixelisle.management.webscoket.disruptor.PictureEditEventProducer;
import cn.lhllhl.pixelisle.management.webscoket.disruptor.PictureEditEventWorkHandler;
import cn.lhllhl.pixelisle.management.webscoket.model.PictureEditRequestMessage;
import cn.lhllhl.pixelisle.model.entity.User;
import cn.lhllhl.pixelisle.service.UserService;
import com.lmax.disruptor.dsl.Disruptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

/** 显式指定独立测试 Redis 的端口，不启动 Spring 应用，也不连接默认数据库。 */
@EnabledIfEnvironmentVariable(named = "PIXELISLE_TEST_REDIS_PORT", matches = "[0-9]+")
class PictureEditLockTest {
    private final long id = ThreadLocalRandom.current().nextLong(Long.MIN_VALUE, -1);
    private final String lockKey = "ws:lock:" + id;
    private final PictureEditStateService state = new PictureEditStateService();
    private final PictureEditHandler handler = new PictureEditHandler();
    private LettuceConnectionFactory factory;
    private RedisTemplate<String, Object> redis;
    private Disruptor<PictureEditEvent> queue;

    @BeforeEach
    void connect() {
        factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("PIXELISLE_TEST_REDIS_PORT")));
        factory.afterPropertiesSet();
        redis = new newRedisConfig().redisTemplate(factory);
        redis.afterPropertiesSet();
        setField(state, "redisTemplate", redis);
    }

    @AfterEach
    void close() {
        if (queue != null) queue.shutdown();
        factory.destroy();
    }

    @Test
    void onlyOneConcurrentRequestGetsTheLock() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CyclicBarrier start = new CyclicBarrier(2);
        try {
            Future<String> a = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return state.acquireLock(id, 7L);
            });
            Future<String> b = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return state.acquireLock(id, 8L);
            });
            String first = a.get(10, TimeUnit.SECONDS);
            String second = b.get(10, TimeUnit.SECONDS);
            assertNotEquals(first == null, second == null);
            assertTrue(state.releaseLock(id, first != null ? first : second));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void expiredGrantCannotRenewReleaseOrChangeANewerEditorsSnapshot() {
        String old = state.acquireLock(id, 7L);
        assertNotNull(old);
        assertTrue(redis.getExpire(lockKey) > 290 && redis.getExpire(lockKey) <= 300);
        assertNull(state.acquireLock(id, 7L));
        assertNull(state.acquireLock(id, 8L));
        redis.expire(lockKey, 0, TimeUnit.SECONDS);
        String current = state.acquireLock(id, 7L);
        assertNotNull(current);
        assertNotEquals(old, current);
        redis.expire(lockKey, 30, TimeUnit.SECONDS);
        assertFalse(state.heartbeat(id, old));
        assertFalse(state.releaseLock(id, old));
        assertTrue(redis.getExpire(lockKey) <= 30);
        assertTrue(state.heartbeat(id, current));
        assertTrue(redis.getExpire(lockKey) > 290);

        PictureEditRequestMessage req = new PictureEditRequestMessage();
        req.setType("OBJECT_ADDED");
        req.setObjectJSON("{\"text\":\"hello\"}");
        req.setTargetId("a");
        assertTrue(state.updateSnapshotIfOwner(id, current, req));
        String snapshot = state.getSnapshotForSync(id);
        assertTrue(snapshot.contains("hello"));
        assertTrue(redis.getExpire("ws:snap:" + id) > 3590);
        assertFalse(state.updateSnapshotIfOwner(id, old, req));
        assertFalse(state.deleteSnapshotIfOwner(id, old));
        assertEquals(snapshot, state.getSnapshotForSync(id));
        assertTrue(state.deleteSnapshotIfOwner(id, current));
        assertTrue(state.deleteSnapshotIfOwner(id, current));
        assertTrue(state.releaseLock(id, current));
        assertFalse(state.releaseLock(id, current));
    }

    @Test
    void sameUserInTwoTabsAndSaveImmediatelyBeforeClose() throws Exception {
        UserService users = mock(UserService.class);
        PictureEditEventProducer producer = new PictureEditEventProducer();
        PictureEditEventWorkHandler worker = new PictureEditEventWorkHandler();
        setField(worker, "pictureEditHandler", handler);
        setField(worker, "userService", users);
        setField(worker, "pictureEditStateService", state);
        setField(handler, "userService", users);
        setField(handler, "pictureEditStateService", state);
        setField(handler, "pictureEditEventProducer", producer);
        queue = new Disruptor<>(PictureEditEvent::new, 8, Executors.defaultThreadFactory());
        queue.handleEventsWithWorkerPool(worker);
        setField(producer, "pictureEditEventDisruptor", queue);
        queue.start();

        Tab owner = new Tab(7L);
        Tab other = new Tab(7L);
        Tab observer = new Tab(8L);
        other.expect("INFO");
        owner.send("ENTER_EDIT");
        observer.expect("ENTER_EDIT");
        String token = handler.getEditToken(owner.socket);
        assertNotNull(token);
        other.expect("ENTER_EDIT");
        other.send("ENTER_EDIT");
        other.expect("ERROR");
        redis.expire(lockKey, 30, TimeUnit.SECONDS);
        other.send("PING");
        other.expect("PONG");
        assertTrue(redis.getExpire(lockKey) <= 30);
        for (String type : new String[]{"EDIT_ACTION", "OBJECT_ADDED", "OBJECT_MODIFIED", "OBJECT_REMOVED",
                "CROP_CHANGE", "OBJECT_MOVING", "OBJECT_SCALING", "OBJECT_ROTATING", "CANVAS_PAN",
                "CANVAS_ZOOM", "OBJECT_SELECTED", "OBJECT_DESELECTED", "SAVE_IMAGE"}) {
            other.send(type);
            other.expect("ERROR");
        }
        other.disconnect();
        observer.expect("INFO");
        assertTrue(state.isLockOwner(id, token));
        assertNull(state.getSnapshotForSync(id));
        owner.send("CROP_CHANGE");
        observer.expect("CROP_CHANGE");
        assertNotNull(state.getSnapshotForSync(id));
        owner.send("SAVE_IMAGE");
        owner.disconnect();
        observer.expect("SAVE_COMPLETE");
        observer.expect("EXIT_EDIT");
        observer.expect("INFO");
        assertNull(state.getSnapshotForSync(id));
        assertFalse(redis.hasKey(lockKey));
        observer.send("ENTER_EDIT");
        observer.expect("ENTER_EDIT");
        observer.send("EXIT_EDIT");
        observer.expect("EXIT_EDIT");
        assertFalse(redis.hasKey(lockKey));
    }

    private class Tab {
        final WebSocketSession socket = mock(WebSocketSession.class);
        final BlockingQueue<String> received = new LinkedBlockingQueue<>();
        volatile boolean open = true;

        Tab(long userId) throws Exception {
            when(socket.isOpen()).thenAnswer(call -> open);
            when(socket.getAttributes()).thenReturn(new ConcurrentHashMap<>());
            socket.getAttributes().put("pictureId", id);
            socket.getAttributes().put("user", User.builder().id(userId).userName("test").build());
            doAnswer(call -> {
                TextMessage message = call.getArgument(0);
                received.add(JSONUtil.parseObj(message.getPayload()).getStr("type"));
                return null;
            }).when(socket).sendMessage(any(TextMessage.class));
            handler.afterConnectionEstablished(socket);
            received.clear();
        }

        void send(String type) throws Exception {
            handler.handleTextMessage(socket, new TextMessage("{\"type\":\"" + type + "\",\"cropParams\":{\"x\":1}}"));
        }

        void expect(String type) throws Exception {
            assertEquals(type, received.poll(5, TimeUnit.SECONDS));
        }

        void disconnect() throws Exception {
            open = false;
            handler.afterConnectionClosed(socket, CloseStatus.NORMAL);
        }
    }
}
