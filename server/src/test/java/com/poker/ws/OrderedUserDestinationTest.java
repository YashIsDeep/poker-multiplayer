package com.poker.ws;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.Message;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.broker.OrderedMessageChannelDecorator;
import org.springframework.messaging.simp.user.UserDestinationMessageHandler;
import org.springframework.messaging.simp.user.UserDestinationResolver;
import org.springframework.messaging.simp.user.UserDestinationResult;
import org.springframework.messaging.support.ExecutorSubscribableChannel;
import org.springframework.messaging.support.ImmutableMessageChannelInterceptor;

/**
 * Pins down how {@code setPreserveReceiveOrder(true)} in {@link WebSocketConfig} affects
 * {@code convertAndSendToUser} from {@link StompRoomEventSink}.
 *
 * <p>Preserving receive order installs an ordered-message interceptor on the client inbound
 * channel, which makes {@code UserDestinationMessageHandler} route every user-destination message
 * through an {@code OrderedMessageChannelDecorator}. That decorator stamps a continuation header on
 * the message and therefore requires a mutable {@code SimpMessageHeaderAccessor}. The handler sends
 * one message instance to every target destination of the user, and the broker channel's
 * {@code ImmutableMessageChannelInterceptor} freezes that instance during the first send, so every
 * target after the first is dropped with "Expected mutable SimpMessageHeaderAccessor".
 */
class OrderedUserDestinationTest {
    private static final List<String> SESSION_IDS = List.of("sess1", "sess2");

    /** Mirrors the production channel wiring and returns the messages the broker channel saw. */
    private List<Message<?>> deliver(
            boolean preserveReceiveOrder,
            boolean freezeOnBrokerChannel,
            int sessionCount,
            boolean mutableSourceHeaders) {
        ExecutorSubscribableChannel inbound = new ExecutorSubscribableChannel();
        ExecutorSubscribableChannel broker = new ExecutorSubscribableChannel();
        if (freezeOnBrokerChannel) {
            // AbstractMessageBrokerConfiguration adds this to the broker channel by default.
            broker.addInterceptor(new ImmutableMessageChannelInterceptor());
        }
        if (preserveReceiveOrder) {
            // What WebSocketConfig#configureStompEndpoints triggers.
            OrderedMessageChannelDecorator.configureInterceptor(inbound, true);
        }

        Set<String> sessions = new LinkedHashSet<>(SESSION_IDS.subList(0, sessionCount));
        Set<String> targets = sessions.stream()
                .map(session -> "/queue/room-user" + session)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        UserDestinationResolver resolver = message -> {
            String destination = SimpMessageHeaderAccessor.getDestination(message.getHeaders());
            return destination != null && destination.startsWith("/user/")
                    ? new UserDestinationResult(
                            destination, targets, "/user/queue/room", "u1", sessions)
                    : null;
        };
        new UserDestinationMessageHandler(inbound, broker, resolver).start();

        List<Message<?>> delivered = new ArrayList<>();
        broker.subscribe(message -> {
            String destination = SimpMessageHeaderAccessor.getDestination(message.getHeaders());
            if (destination != null && destination.startsWith("/queue/room-user")) {
                delivered.add(message);
            }
        });

        SimpMessagingTemplate template = new SimpMessagingTemplate(broker);
        if (mutableSourceHeaders) {
            SimpMessageHeaderAccessor accessor =
                    SimpMessageHeaderAccessor.create(SimpMessageType.MESSAGE);
            accessor.setLeaveMutable(true);
            template.convertAndSendToUser(
                    "u1", "/queue/room", Map.of("hand", 1), accessor.getMessageHeaders());
        } else {
            template.convertAndSendToUser("u1", "/queue/room", Map.of("hand", 1));
        }
        return delivered;
    }

    @Test
    void oneSessionPerUserIsUnaffected() {
        assertThat(deliver(true, true, 1, false)).hasSize(1);
    }

    @Test
    void droppingPreserveReceiveOrderDeliversToEverySession() {
        assertThat(deliver(false, true, 2, false)).hasSize(2);
    }

    @Test
    void anUnfrozenBrokerChannelDeliversToEverySession() {
        assertThat(deliver(true, false, 2, false)).hasSize(2);
    }

    @Test
    void mutableHeadersAtTheSourceDoNotHelp() {
        // The handler rewraps the message anyway, so the source headers change nothing.
        assertThat(deliver(true, true, 2, true)).hasSize(1);
    }

    @Test
    @Disabled("Reproduces the current defect: the second session is dropped. Enable with the fix.")
    void everySessionOfAUserReceivesTheRoomSnapshot() {
        assertThat(deliver(true, true, 2, false)).hasSize(2);
    }
}
