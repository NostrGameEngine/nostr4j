/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 *
 * 1. Redistributions of source code must retain the above copyright notice, this
 *    list of conditions and the following disclaimer.
 *
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 *
 * 3. Neither the name of the copyright holder nor the names of its
 *    contributors may be used to endorse or promote products derived from
 *    this software without specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
 * FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
 * DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
 * SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
 * CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
 * OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
 * OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */

package org.ngengine.nostr4j.rtc;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.ngengine.nostr4j.event.SignedNostrEvent;
import org.ngengine.nostr4j.keypair.NostrKeyPair;
import org.ngengine.nostr4j.rtc.NostrTURNPool.TURNTransport;
import org.ngengine.nostr4j.rtc.delivery.AcknowledgedDeliveryTracker;
import org.ngengine.nostr4j.rtc.delivery.AcknowledgedDeliveryTracker.PendingDelivery;
import org.ngengine.nostr4j.rtc.delivery.DeliveryTransportReplacedException;
import org.ngengine.nostr4j.rtc.listeners.NostrTURNChannelListener;
import org.ngengine.nostr4j.rtc.signal.NostrRTCLocalPeer;
import org.ngengine.nostr4j.rtc.signal.NostrRTCPeer;
import org.ngengine.nostr4j.rtc.signal.NostrRTCProtocolVersion;
import org.ngengine.nostr4j.rtc.turn.NostrTURNAckEvent;
import org.ngengine.nostr4j.rtc.turn.NostrTURNChallengeEvent;
import org.ngengine.nostr4j.rtc.turn.NostrTURNCodec;
import org.ngengine.nostr4j.rtc.turn.NostrTURNConnectEvent;
import org.ngengine.nostr4j.rtc.turn.NostrTURNDataEvent;
import org.ngengine.nostr4j.rtc.turn.NostrTURNDeliveryAckEvent;
import org.ngengine.nostr4j.rtc.turn.NostrTURNDisconnectEvent;
import org.ngengine.nostr4j.rtc.turn.NostrTURNEvent;
import org.ngengine.nostr4j.rtc.turn.NostrTURNRoutingHash;
import org.ngengine.platform.AsyncExecutor;
import org.ngengine.platform.AsyncTask;
import org.ngengine.platform.ExecutionQueue;
import org.ngengine.platform.NGEPlatform;

/**
 * A virtual socket (vsocket) over TURN protocol.
 *
 * Represents an authenticated bidirectional channel between two peers via a TURN server.
 * The underlying session lifecycle is managed by NostrTURNPool.SessionManager.
 *
 * This class is just a convenient handle to send/receive data and listen for events.
 */
public final class NostrTURNChannel {

    private static final Logger logger = Logger.getLogger(NostrTURNChannel.class.getName());
    private static final AtomicLong VSOCKET_COUNTER = new AtomicLong(1L);

    private static final long DELIVERY_ACK_TIMEOUT_MS = 12000L;
    private static final long CONNECT_ACK_TIMEOUT_MS = 5000L;
    private static final long CONNECT_PREPARATION_TIMEOUT_MS = 30000L;

    private final List<NostrTURNChannelListener> listeners = new CopyOnWriteArrayList<>();

    private final ByteBuffer encryptionKey;
    private final ByteBuffer outgoingRoutingHash;
    private final ByteBuffer incomingRoutingHash;

    private volatile TURNTransport transport;
    private volatile NostrTURNDataEvent incomingDataEvent;
    private volatile NostrTURNDataEvent outgoingDataEvent;
    private volatile NostrTURNDeliveryAckEvent outgoingDeliveryAckEvent;
    private final long vSocketId;
    private volatile int state = 0;
    // Guarded by this; invalidates delayed encoding, send completions and ACK timers.
    private volatile long connectAttempt = 0L;
    private volatile boolean resurrecting = false;
    private volatile boolean closed = false;
    private volatile long nextResurrectionAttemptAtMs = 0L;

    private final NostrRTCLocalPeer localPeer;
    private final NostrRTCPeer remotePeer;
    private volatile String turnServer; // can change due to redirects
    private final NostrKeyPair roomKeyPair;
    private final String channelLabel;
    private final boolean requiresDeliveryAck;
    private final int maxDiff;
    private final AtomicInteger outgoingMessageCounter = new AtomicInteger(1);
    private final AsyncExecutor ackTimeoutExecutor;
    private final AcknowledgedDeliveryTracker deliveryTracker;
    private final AsyncExecutor inboundPayloadExecutor;
    private final ExecutionQueue inboundPayloadDispatchQueue;
    private volatile AsyncTask<Void> connectAckDeadlineTask;
    private final AtomicBoolean localResourcesClosed = new AtomicBoolean(false);

    // private final String channelLabel;
    // private final String sessionId;
    // private final String protocolId;
    // private final String applicationId;

    NostrTURNChannel(
        NostrRTCLocalPeer localPeer,
        NostrRTCPeer remotePeer,
        String turnServerUrl,
        NostrKeyPair roomKeyPair,
        String channelLabel,
        boolean reliable,
        int maxDiff
    ) {
        this.turnServer = Objects.requireNonNull(turnServerUrl, "TURN server URL cannot be null");
        this.encryptionKey = NGEPlatform.get().randomBytesBuffer(32).asReadOnlyBuffer();
        this.roomKeyPair = Objects.requireNonNull(roomKeyPair, "Room key pair cannot be null");
        this.localPeer = Objects.requireNonNull(localPeer, "Local peer cannot be null");
        this.remotePeer = Objects.requireNonNull(remotePeer, "Remote peer cannot be null");
        this.channelLabel = Objects.requireNonNull(channelLabel, "Channel label cannot be null");
        int negotiatedVersion = Math.min(localPeer.getNipDcVersion(), remotePeer.getNipDcVersion());
        if (negotiatedVersion >= NostrRTCProtocolVersion.ROUTING_HASH_VERSION) {
            this.outgoingRoutingHash = computeRoutingHash(localPeer, remotePeer, channelLabel);
            this.incomingRoutingHash = computeRoutingHash(remotePeer, localPeer, channelLabel);
        } else {
            this.outgoingRoutingHash = null;
            this.incomingRoutingHash = null;
        }
        this.requiresDeliveryAck = reliable;
        this.maxDiff = maxDiff;
        this.vSocketId = nextVsocketId();
        this.ackTimeoutExecutor = NGEPlatform.get().newAsyncExecutor(NostrTURNChannel.class.getSimpleName() + "-ack-timeout");
        this.deliveryTracker =
            new AcknowledgedDeliveryTracker(
                "TURN",
                DELIVERY_ACK_TIMEOUT_MS,
                AcknowledgedDeliveryTracker.DEFAULT_MAX_PENDING_DELIVERIES,
                ackTimeoutExecutor,
                pending -> logger.warning("TURN delivery_ack timed out; retrying write later " + describePendingWrite(pending))
            );
        this.inboundPayloadExecutor =
            NGEPlatform.get().newAsyncExecutor(NostrTURNChannel.class.getSimpleName() + "-inbound-payload");
        this.inboundPayloadDispatchQueue = NGEPlatform.get().newExecutionQueue();
    }

    private static long nextVsocketId() {
        long id = VSOCKET_COUNTER.getAndIncrement();
        if (id == 0L) {
            return VSOCKET_COUNTER.getAndIncrement();
        }
        return id;
    }

    void addListener(NostrTURNChannelListener listener) {
        listeners.add(listener);
    }

    void removeListener(NostrTURNChannelListener listener) {
        listeners.remove(listener);
    }

    String getServerUrl() {
        return turnServer;
    }

    void setResurrecting(boolean b) {
        this.resurrecting = b;
    }

    boolean isResurrecting() {
        return resurrecting;
    }

    synchronized boolean beginResurrection(long nowMs) {
        if (closed || isConnected() || isConnectPending() || resurrecting || !canAttemptResurrection(nowMs)) {
            return false;
        }
        resurrecting = true;
        return true;
    }

    boolean canAttemptResurrection(long nowMs) {
        return nowMs >= nextResurrectionAttemptAtMs;
    }

    void clearResurrectionBackoff() {
        nextResurrectionAttemptAtMs = 0L;
    }

    void backoffResurrection(long nowMs, long backoffMs) {
        nextResurrectionAttemptAtMs = nowMs + backoffMs;
    }

    private synchronized void disconnect() {
        cancelConnectAckTimeout();
        this.outgoingDataEvent = null;
        this.incomingDataEvent = null;
        this.outgoingDeliveryAckEvent = null;
        failPendingWrites(new IllegalStateException("TURN channel disconnected"));
        this.state = 0;
        setTransport(null);
    }

    void redirectTo(String newTurnServer) {
        // set turn server and disconnect, this will force resurrection on the new turn
        this.turnServer = newTurnServer;
        disconnect();
    }

    synchronized void setTransport(TURNTransport transport) {
        if (transport != null && (closed || transport.isClosed())) {
            return;
        }
        TURNTransport previous = this.transport;
        if (previous == transport) {
            return;
        }
        if (previous != null) {
            previous.removeUser(this);
        }
        this.transport = transport;
        if (transport != null) {
            transport.addUser(this);
            if (transport.isClosed()) {
                setTransport(null);
                return;
            }
        }
        if (transport == null || previous != null) {
            this.outgoingDataEvent = null;
            this.incomingDataEvent = null;
            this.outgoingDeliveryAckEvent = null;
            cancelConnectAckTimeout();
            failPendingWrites(new DeliveryTransportReplacedException("TURN"));
            this.state = 0;
        }
    }

    synchronized void detachTransport(TURNTransport expected) {
        if (this.transport == expected) {
            setTransport(null);
        }
    }

    boolean isUsingTransport(TURNTransport expected) {
        return !closed && this.transport == expected && !expected.isClosed();
    }

    /**
     * Local registration epoch, including reconnects of the same channel handle.
     */
    long getConnectionGeneration() {
        return connectAttempt;
    }

    boolean isReady() {
        return state == 2 && this.transport != null && this.transport.isConnected();
    }

    synchronized boolean isConnectPending() {
        return !closed && state == 1 && transport != null && transport.isConnected();
    }

    boolean isConnected() {
        return state == 2 && this.transport != null && this.transport.isConnected();
    }

    private synchronized void cancelConnectAckTimeout() {
        connectAttempt++;
        AsyncTask<Void> task = connectAckDeadlineTask;
        if (task != null) {
            task.cancel();
            connectAckDeadlineTask = null;
        }
    }

    private synchronized void scheduleConnectAckTimeout(long timeoutMs) {
        cancelConnectAckTimeout();
        if (closed || state != 1) {
            return;
        }
        TURNTransport expectedTransport = this.transport;
        long expectedAttempt = connectAttempt;
        connectAckDeadlineTask =
            ackTimeoutExecutor.runLater(
                () -> {
                    synchronized (NostrTURNChannel.this) {
                        if (closed || state != 1 || connectAttempt != expectedAttempt || transport != expectedTransport) {
                            return null;
                        }
                        connectAckDeadlineTask = null;
                        connectAttempt++;
                        logger.fine("TURN connect ack timed out; resetting half-open state");
                        state = 0;
                        openConnectionMaybe();
                        return null;
                    }
                },
                timeoutMs,
                TimeUnit.MILLISECONDS
            );
    }

    AsyncTask<Boolean> write(ByteBuffer payload) {
        TURNTransport currentTransport = this.transport;
        if (!isReady() || currentTransport == null || !currentTransport.isConnected()) {
            return AsyncTask.completed(Boolean.FALSE);
        }

        if (outgoingDataEvent == null) {
            outgoingDataEvent =
                NostrTURNDataEvent.createOutgoing(
                    localPeer,
                    remotePeer,
                    roomKeyPair,
                    channelLabel,
                    vSocketId,
                    encryptionKey.asReadOnlyBuffer(),
                    outgoingRoutingHash == null ? null : outgoingRoutingHash.asReadOnlyBuffer()
                );
        }
        final int messageId = nextOutgoingMessageId();
        final Long packetId = NostrRTCChannel.tryExtractPacketId(payload);
        return AsyncTask.create((resolve, reject) -> {
            if (requiresDeliveryAck) {
                try {
                    deliveryTracker.register(messageId, packetId, resolve, reject);
                } catch (Throwable error) {
                    reject.accept(error);
                    return;
                }
            }

            outgoingDataEvent
                .encodeToFrame(List.of(payload), messageId)
                .compose(bbf -> {
                    TURNTransport activeTransport = this.transport;
                    if (activeTransport == null || activeTransport != currentTransport || !activeTransport.isConnected()) {
                        return AsyncTask.completed(Boolean.FALSE);
                    }
                    if (
                        requiresDeliveryAck &&
                        !deliveryTracker.setExpectedReceipt(messageId, NostrTURNDataEvent.deliveryReceiptHash(bbf))
                    ) {
                        return AsyncTask.completed(Boolean.FALSE);
                    }
                    return activeTransport.getTransport().sendBinary(bbf).then(v -> Boolean.TRUE);
                })
                .then(sent -> {
                    if (requiresDeliveryAck) {
                        if (!Boolean.TRUE.equals(sent)) {
                            deliveryTracker.resolve(messageId, false);
                        }
                    } else {
                        resolve.accept(Boolean.TRUE.equals(sent));
                    }
                    return null;
                })
                .catchException(ex -> {
                    if (requiresDeliveryAck) {
                        deliveryTracker.fail(messageId, ex);
                    } else {
                        reject.accept(ex);
                    }
                });
        });
    }

    void close(String reason) {
        close(reason, null);
    }

    /**
     * Retires a physical TURN handle while its owning logical endpoint remains live.
     */
    void closeForTransportReplacement(String reason, BooleanSupplier logicalEndpointActive) {
        close(reason, Objects.requireNonNull(logicalEndpointActive));
    }

    private void close(String reason, BooleanSupplier logicalEndpointActive) {
        // A shared transport can keep its handshake pending after this channel leaves.
        // End the attempt here, under the same lock as beginResurrection().
        synchronized (this) {
            if (closed) {
                return;
            }
            resurrecting = false;
            closed = true;
            clearResurrectionBackoff();
        }
        if (shouldSendDisconnectOnLocalClose()) {
            NostrTURNDisconnectEvent disconnectEvent = NostrTURNDisconnectEvent.createDisconnect(
                localPeer,
                remotePeer,
                roomKeyPair,
                channelLabel,
                vSocketId,
                reason,
                false
            );
            sendControlEvent(disconnectEvent);
        }
        cancelConnectAckTimeout();
        // Full endpoint close may win after the owner detached us, including during control submission.
        failPendingWrites(
            logicalEndpointActive != null && logicalEndpointActive.getAsBoolean()
                ? new DeliveryTransportReplacedException("TURN")
                : new IllegalStateException("TURN channel closed: " + reason)
        );
        for (NostrTURNChannelListener l : listeners) {
            try {
                l.onTurnChannelClosed(this, reason);
            } catch (Throwable e) {
                logger.log(Level.SEVERE, "Exception in listener", e);
            }
        }
        closeLocalResources();
        disconnect();
    }

    private boolean shouldSendDisconnectOnLocalClose() {
        TURNTransport currentTransport = this.transport;
        if (currentTransport == null || !currentTransport.isConnected()) {
            return false;
        }
        // state=2: fully connected channel. state=1: half-open CONNECT may already be accepted server-side.
        return state == 2 || state == 1;
    }

    private void closeFromPeer(String reason, boolean error) {
        synchronized (this) {
            if (closed) {
                return;
            }
            resurrecting = false;
            closed = true;
            clearResurrectionBackoff();
        }
        cancelConnectAckTimeout();
        // Detach the old physical registration before resolving any in-flight application write.
        // Its logical owner may retain the immutable queued packet for a replacement transport.
        for (NostrTURNChannelListener l : listeners) {
            try {
                l.onTurnChannelClosed(this, reason);
            } catch (Throwable e) {
                logger.log(Level.SEVERE, "Exception in listener", e);
            }
        }
        boolean replacement = false;
        if (!error) {
            for (NostrTURNChannelListener l : listeners) {
                try {
                    replacement |= l.isLogicalOwnerActive(this);
                } catch (Throwable e) {
                    logger.log(Level.SEVERE, "Exception in owner liveness check", e);
                }
            }
        }
        String diagnosticReason = reason == null ? "" : reason.replaceAll("[\\p{Cntrl}]", "?");
        if (diagnosticReason.length() > 128) diagnosticReason = diagnosticReason.substring(0, 128);
        logger.log(
            Level.INFO,
            "TURN_PEER_CLOSED error={0} logicalReplacement={1} reason={2}",
            new Object[] { Boolean.valueOf(error), Boolean.valueOf(replacement), diagnosticReason }
        );
        failPendingWrites(
            replacement
                ? new DeliveryTransportReplacedException("TURN")
                : new IllegalStateException("TURN channel closed by peer: " + reason)
        );
        disconnect();
        closeLocalResources();
    }

    private void closeLocalResources() {
        if (!localResourcesClosed.compareAndSet(false, true)) {
            return;
        }
        try {
            inboundPayloadDispatchQueue.close();
        } catch (IOException e) {
            logger.log(Level.FINE, "Failed to close TURN inbound payload dispatch queue", e);
        }
        deliveryTracker.close();
        ackTimeoutExecutor.close();
        inboundPayloadExecutor.close();
    }

    boolean isClosed() {
        return closed;
    }

    void onError(Throwable e, TURNTransport expected) {
        if (isUsingTransport(expected)) onError(e);
    }

    void onError(Throwable e) {
        failPendingWrites(e == null ? new RuntimeException("TURN channel error") : e);
        logger.log(Level.SEVERE, "TURN channel error", e);
        for (NostrTURNChannelListener l : listeners) {
            try {
                l.onTurnChannelError(this, e);
            } catch (Throwable e2) {
                logger.log(Level.SEVERE, "Exception in listener", e2);
            }
        }
    }

    void onConnectionMessage(String msg) {
        logger.fine("TURN: Received connection message: " + msg);
    }

    void openConnectionMaybe() {
        openConnectionMaybe(this.transport);
    }

    void openConnectionMaybe(TURNTransport currentTransport) {
        if (closed || state != 0) {
            return;
        }
        if (currentTransport == null || !isUsingTransport(currentTransport) || !currentTransport.isConnected()) {
            return;
        }
        byte[] challengeFrame = currentTransport.getLastChallengeFrame();
        if (challengeFrame == null || challengeFrame.length == 0) {
            return;
        }
        try {
            SignedNostrEvent header = NostrTURNCodec.decodeHeader(ByteBuffer.wrap(challengeFrame).asReadOnlyBuffer());
            if (header.getKind() != NostrTURNEvent.KIND) {
                return;
            }
            if (!"challenge".equals(header.getFirstTagFirstValue("t"))) {
                return;
            }
            NostrTURNChallengeEvent challengeEvent = NostrTURNChallengeEvent.parseIncoming(header, localPeer, maxDiff);
            handleChallengeEvent(challengeEvent, currentTransport);
        } catch (Exception ex) {
            logger.log(Level.FINE, "TURN: Failed to replay cached challenge", ex);
        }
    }

    private synchronized void handleChallengeEvent(NostrTURNChallengeEvent challengeEvent, TURNTransport expected) {
        if (challengeEvent == null || closed || state != 0 || (expected != null && !isUsingTransport(expected))) {
            return;
        }
        String redirect = challengeEvent.getRedirect();
        if (redirect != null && !redirect.isEmpty() && !redirect.equals(turnServer)) {
            logger.fine("TURN: Redirecting to " + redirect);
            redirectTo(redirect);
            return;
        }
        String challenge = challengeEvent.getChallenge();
        int requiredDifficulty = challengeEvent.getRequiredDifficulty();
        NostrTURNConnectEvent connection = NostrTURNConnectEvent.createConnect(
            localPeer,
            remotePeer,
            roomKeyPair,
            channelLabel,
            challenge,
            vSocketId,
            requiredDifficulty
        );
        state = 1;
        // Signing and proof-of-work can outlast the server's ACK window. Bound
        // preparation separately, then start the ACK deadline at wire submission.
        scheduleConnectAckTimeout(CONNECT_PREPARATION_TIMEOUT_MS);
        sendControlEvent(connection);
    }

    private void onPayload(ByteBuffer payload) {
        for (NostrTURNChannelListener l : listeners) {
            try {
                l.onTurnChannelMessage(this, payload);
            } catch (Throwable e) {
                logger.log(Level.SEVERE, "Exception in listener", e);
            }
        }
    }

    /**
     * Try handling data packet.
     * When called without header, it will attempt the quick path -> compare with previous
     * header assuming the other peer is reusing it.
     * When called with header, it will go through the full parsing and validation.
     *
     * Call this first with no header to try the quick path
     *  -> if it returns false, try again after parsing the header for the slow path
     * @param msg
     * @param header
     * @return true if the message was handled, false otherwise
     */
    boolean tryHandleData(ByteBuffer msg, SignedNostrEvent header, int messageId) {
        return tryHandleData(msg, header, messageId, null);
    }

    private boolean tryHandleData(ByteBuffer msg, SignedNostrEvent header, int messageId, TURNTransport expected) {
        if (header == null) {
            return false;
        }

        if (state != 2) {
            logger.warning("TURN: Received data in invalid state " + state);
            return true;
        }

        long envelopeVsocketId = NostrTURNCodec.extractVsocketId(msg);
        final NostrTURNDataEvent receivedData = NostrTURNDataEvent.parseIncoming(
            header,
            localPeer,
            remotePeer,
            roomKeyPair,
            channelLabel,
            envelopeVsocketId,
            incomingRoutingHash == null ? null : incomingRoutingHash.asReadOnlyBuffer()
        );

        synchronized (this) {
            if (expected != null && !isUsingTransport(expected)) return true;
            incomingDataEvent = receivedData;
        }
        ByteBuffer receivedFrame = copyPayload(msg);
        receivedData
            .decodeFramePayloads(receivedFrame)
            .compose(ps -> {
                if (expected != null && !isUsingTransport(expected)) return AsyncTask.completed(null);
                List<Long> packetIds = new ArrayList<Long>();
                List<AsyncTask<Void>> dispatches = new ArrayList<AsyncTask<Void>>();
                for (ByteBuffer payload : ps) {
                    Long packetId = NostrRTCChannel.tryExtractPacketId(payload);
                    if (packetId != null) {
                        packetIds.add(packetId);
                    }
                    dispatches.add(enqueuePayloadDispatch(payload, expected));
                }
                return AsyncTask
                    .all(dispatches)
                    .then(ignored -> {
                        if (requiresDeliveryAck && (expected == null || isUsingTransport(expected))) {
                            sendDeliveryAck(messageId, receivedData, receivedFrame);
                        }
                        logger.fine(() ->
                            "TURN data delivered to channel listeners " +
                            describeInboundDelivery(messageId, packetIds, ps.size())
                        );
                        return null;
                    });
            })
            .catchException(ex -> {
                if (expected == null || isUsingTransport(expected)) handleTargetedInboundDecodeFailure(messageId, ex);
            });

        return true;
    }

    private void handleTargetedInboundDecodeFailure(int messageId, Throwable ex) {
        RuntimeException error = new RuntimeException("TURN payload decode failed " + describeTurnContext(messageId, null), ex);
        onError(error);
        close("turn-payload-decode-failed");
    }

    void onBinaryMessage(ByteBuffer msg) {
        onBinaryMessage(msg, null);
    }

    void onBinaryMessage(ByteBuffer msg, TURNTransport expected) {
        if (expected != null && !isUsingTransport(expected)) return;
        long envelopeVsocketId;
        int envelopeMessageId;
        try {
            envelopeVsocketId = NostrTURNCodec.extractVsocketId(msg);
            envelopeMessageId = NostrTURNCodec.extractMessageId(msg);
        } catch (Exception e) {
            logger.log(Level.WARNING, "TURN: Invalid binary frame", e);
            return;
        }

        SignedNostrEvent header;
        try {
            header = NostrTURNCodec.decodeHeader(msg);
        } catch (Exception e) {
            logger.log(Level.WARNING, "TURN: Invalid binary frame", e);
            return;
        }
        if (header.getKind() != NostrTURNEvent.KIND) {
            logger.warning("TURN: Invalid event kind " + header.getKind());
            return;
        }

        String type = header.getFirstTagFirstValue("t");
        if (type == null || type.isEmpty()) {
            logger.warning("TURN: No event type in header");
            return;
        }

        switch (type) {
            case "data":
                {
                    if (envelopeVsocketId == 0L) {
                        throw new IllegalArgumentException("TURN data must have non-zero envelope vsocketId");
                    }
                    if (envelopeMessageId == 0) {
                        throw new IllegalArgumentException("TURN data must have non-zero messageId");
                    }
                    if (envelopeVsocketId != vSocketId) {
                        return;
                    }
                    if (state != 2) {
                        logger.warning(
                            "TURN: Received data in invalid state " + state + " " + describeTurnContext(envelopeMessageId, null)
                        );
                        return;
                    }
                    tryHandleData(msg, header, envelopeMessageId, expected);
                    break;
                }
            case "delivery_ack":
                {
                    if (!requiresDeliveryAck) {
                        break;
                    }
                    if (envelopeVsocketId == 0L) {
                        throw new IllegalArgumentException("TURN delivery_ack must have non-zero envelope vsocketId");
                    }
                    if (envelopeMessageId == 0) {
                        throw new IllegalArgumentException("TURN delivery_ack must have non-zero messageId");
                    }
                    if (envelopeVsocketId != vSocketId) {
                        return;
                    }
                    if (state != 2) {
                        logger.warning(
                            "TURN: Received delivery_ack in invalid state " +
                            state +
                            " " +
                            describeTurnContext(envelopeMessageId, null)
                        );
                        return;
                    }
                    NostrTURNDeliveryAckEvent.parseIncoming(
                        header,
                        localPeer,
                        remotePeer,
                        envelopeVsocketId,
                        envelopeMessageId
                    );
                    List<ByteBuffer> receipts = new ArrayList<>();
                    NostrTURNCodec.decodePayloadBuffers(msg, receipts);
                    NostrTURNDataEvent sentData = outgoingDataEvent;
                    if (receipts.size() != 1 || sentData == null) return;
                    sentData
                        .decodeDeliveryReceipt(receipts.get(0))
                        .then(receipt -> {
                            if (expected == null || isUsingTransport(expected)) completePendingWrite(
                                envelopeMessageId,
                                receipt
                            );
                            return null;
                        })
                        .catchException(error -> logger.fine("Ignoring invalid TURN delivery receipt"));
                    break;
                }
            case "challenge":
                {
                    if (envelopeVsocketId != 0L) {
                        throw new IllegalArgumentException("TURN challenge must have envelope vsocketId=0");
                    }
                    if (envelopeMessageId != 0) {
                        throw new IllegalArgumentException("TURN challenge must have messageId=0");
                    }
                    if (state != 0) {
                        logger.warning("TURN: Received challenge in invalid state " + state);
                        return;
                    }
                    NostrTURNChallengeEvent challengeEvent = NostrTURNChallengeEvent.parseIncoming(header, localPeer, maxDiff);
                    handleChallengeEvent(challengeEvent, expected);
                    break;
                }
            case "ack":
                {
                    if (envelopeVsocketId == 0L) {
                        throw new IllegalArgumentException("TURN ack must have non-zero envelope vsocketId");
                    }
                    if (envelopeMessageId != 0) {
                        throw new IllegalArgumentException("TURN ack must have messageId=0");
                    }
                    if (envelopeVsocketId != vSocketId) {
                        return;
                    }
                    synchronized (this) {
                        if (closed || state != 1 || (expected != null && !isUsingTransport(expected))) {
                            logger.warning("TURN: Received ack in invalid state " + state);
                            return;
                        }
                        NostrTURNAckEvent.parseIncoming(header, envelopeVsocketId);
                        cancelConnectAckTimeout();
                        state = 2;
                    }

                    // Application callbacks must run outside the channel monitor.
                    for (NostrTURNChannelListener l : listeners) {
                        if (expected != null && !isUsingTransport(expected)) break;
                        try {
                            l.onTurnChannelReady(this);
                        } catch (Throwable e) {
                            logger.log(Level.SEVERE, "Exception in listener", e);
                        }
                    }

                    break;
                }
            case "disconnect":
                {
                    if (envelopeVsocketId == 0L) {
                        throw new IllegalArgumentException("TURN disconnect must have non-zero envelope vsocketId");
                    }
                    if (envelopeMessageId != 0) {
                        throw new IllegalArgumentException("TURN disconnect must have messageId=0");
                    }
                    if (envelopeVsocketId != vSocketId) {
                        return;
                    }
                    NostrTURNDisconnectEvent disconnectEvent = NostrTURNDisconnectEvent.parseIncoming(
                        header,
                        localPeer,
                        roomKeyPair,
                        remotePeer,
                        channelLabel,
                        envelopeVsocketId
                    );
                    if (expected != null && !isUsingTransport(expected)) return;
                    String reason = disconnectEvent.getReason();
                    boolean error = disconnectEvent.isError();
                    logger.fine("TURN: Disconnected by peer. Reason: " + reason + ", error  " + error);
                    if (error) {
                        for (NostrTURNChannelListener l : listeners) {
                            try {
                                l.onTurnChannelError(this, new RuntimeException(reason));
                            } catch (Throwable e) {
                                logger.log(Level.SEVERE, "Exception in listener", e);
                            }
                        }
                    }

                    closeFromPeer(reason, error);
                    break;
                }
            default:
                logger.warning("TURN: Unknown event type " + type);
                break;
        }
    }

    long getRoutingVsocketId() {
        return vSocketId;
    }

    private synchronized void sendControlEvent(NostrTURNEvent event) {
        TURNTransport currentTransport = this.transport;
        if (currentTransport == null || !currentTransport.isConnected()) {
            logger.fine("TURN channel has no active transport, cannot send control event");
            if (event instanceof NostrTURNConnectEvent) {
                cancelConnectAckTimeout();
                state = 0;
            }
            return;
        }
        final AtomicLong expectedAttempt = new AtomicLong(connectAttempt);
        final boolean connecting = event instanceof NostrTURNConnectEvent;
        event
            .encodeToFrame(null)
            .compose(bbf -> {
                synchronized (NostrTURNChannel.this) {
                    if (
                        connecting &&
                        (closed || state != 1 || connectAttempt != expectedAttempt.get() || transport != currentTransport)
                    ) {
                        return AsyncTask.completed(null);
                    }
                    if (connecting) {
                        scheduleConnectAckTimeout(CONNECT_ACK_TIMEOUT_MS);
                        expectedAttempt.set(connectAttempt);
                    }
                    return currentTransport.getTransport().sendBinary(bbf);
                }
            })
            .catchException(ex -> {
                logger.log(Level.FINE, "Failed to send TURN event: {0}", ex);
                synchronized (NostrTURNChannel.this) {
                    if (
                        connecting &&
                        !closed &&
                        state == 1 &&
                        connectAttempt == expectedAttempt.get() &&
                        transport == currentTransport
                    ) {
                        cancelConnectAckTimeout();
                        state = 0;
                        setTransport(null);
                    }
                }
            });
    }

    private int nextOutgoingMessageId() {
        int id = outgoingMessageCounter.getAndIncrement();
        if (id == 0) {
            return outgoingMessageCounter.getAndIncrement();
        }
        return id;
    }

    private void completePendingWrite(int messageId, String receipt) {
        PendingDelivery pending = deliveryTracker.completeAuthenticated(messageId, receipt);
        if (pending != null) {
            logger.fine(() -> "TURN delivery_ack received " + describePendingWrite(pending));
        } else {
            logger.fine(() ->
                "TURN delivery_ack received for unknown messageId=" + messageId + " " + describeTurnContext(messageId, null)
            );
        }
    }

    private void failPendingWrites(Throwable error) {
        deliveryTracker.failAll(error == null ? new RuntimeException("TURN write failed") : error);
    }

    private void sendDeliveryAck(int messageId, NostrTURNDataEvent receivedData, ByteBuffer frame) {
        if (messageId == 0 || state != 2) {
            return;
        }
        TURNTransport currentTransport = this.transport;
        if (currentTransport == null || !currentTransport.isConnected()) {
            return;
        }
        if (outgoingDeliveryAckEvent == null) {
            outgoingDeliveryAckEvent =
                NostrTURNDeliveryAckEvent.createOutgoing(localPeer, remotePeer, roomKeyPair, channelLabel, vSocketId);
        }
        final NostrTURNDeliveryAckEvent ackEvent = outgoingDeliveryAckEvent;
        receivedData
            .createDeliveryReceipt(frame)
            .compose(receipt -> ackEvent.encodeToFrame(List.of(receipt), messageId))
            .compose(bbf -> {
                TURNTransport activeTransport = this.transport;
                if (activeTransport == null || activeTransport != currentTransport || !activeTransport.isConnected()) {
                    return AsyncTask.completed(null);
                }
                return activeTransport.getTransport().sendBinary(bbf);
            })
            .catchException(ex -> {
                logger.log(Level.FINE, "Failed to send TURN delivery_ack " + describeTurnContext(messageId, null), ex);
            });
    }

    private AsyncTask<Void> enqueuePayloadDispatch(ByteBuffer payload, TURNTransport expected) {
        if (closed || (expected != null && !isUsingTransport(expected))) {
            return AsyncTask.completed(null);
        }
        final ByteBuffer payloadCopy = copyPayload(payload);
        return AsyncTask.create((resolveOuter, rejectOuter) -> {
            inboundPayloadDispatchQueue.enqueue((resolve, reject) -> {
                if (closed || (expected != null && !isUsingTransport(expected))) {
                    resolve.accept(null);
                    resolveOuter.accept(null);
                    return;
                }
                inboundPayloadExecutor
                    .run(() -> {
                        if (!closed && (expected == null || isUsingTransport(expected))) {
                            onPayload(payloadCopy.asReadOnlyBuffer());
                        }
                        return null;
                    })
                    .then(ignored -> {
                        resolve.accept(null);
                        resolveOuter.accept(null);
                        return null;
                    })
                    .catchException(ex -> {
                        logger.log(Level.FINE, "TURN payload dispatch queue recovered after listener failure", ex);
                        resolve.accept(null);
                        resolveOuter.accept(null);
                    });
            });
        });
    }

    private static ByteBuffer copyPayload(ByteBuffer payload) {
        ByteBuffer copy = ByteBuffer.allocate(payload.remaining());
        copy.put(payload.duplicate());
        copy.flip();
        return copy.asReadOnlyBuffer();
    }

    private String describeInboundDelivery(int messageId, List<Long> packetIds, int payloadCount) {
        return (
            describeTurnContext(messageId, packetIds.isEmpty() ? null : packetIds.get(0)) +
            ", payloadCount=" +
            payloadCount +
            ", packetIds=" +
            packetIds
        );
    }

    private String describePendingWrite(PendingDelivery pendingWrite) {
        return (
            describeTurnContext((int) pendingWrite.getAttemptId(), pendingWrite.getPacketId()) +
            ", ageMs=" +
            pendingWrite.getAgeMs() +
            ", pendingAcks=" +
            deliveryTracker.size()
        );
    }

    private String describeTurnContext(int messageId, Long packetId) {
        return (
            "channel=" +
            channelLabel +
            ", vsocketId=" +
            vSocketId +
            ", messageId=" +
            messageId +
            (packetId == null ? "" : ", packetId=" + packetId.longValue()) +
            ", localSession=" +
            localPeer.getSessionId() +
            ", remoteSession=" +
            remotePeer.getSessionId() +
            ", state=" +
            state +
            ", transportConnected=" +
            (transport != null && transport.isConnected())
        );
    }

    private static ByteBuffer computeRoutingHash(NostrRTCPeer sourcePeer, NostrRTCPeer targetPeer, String channelLabel) {
        return NostrTURNRoutingHash.compute(
            sourcePeer.getRoomPubkey(),
            channelLabel,
            sourcePeer.getSessionId(),
            targetPeer.getSessionId(),
            sourcePeer.getProtocolId(),
            sourcePeer.getApplicationId(),
            sourcePeer.getPubkey(),
            targetPeer.getPubkey()
        );
    }
}
