package graalgo.p3chan.nodes;

import com.oracle.truffle.api.frame.VirtualFrame;

import graalgo.frontend.GoExprNode;
import graalgo.frontend.GoStmtNode;
import graalgo.frontend.Json;
import graalgo.frontend.NodeFactory;
import graalgo.jfr.ChannelOp;
import graalgo.values.GoKind;
import graalgo.runtime.ChanOps;

/**
 * {@code ch <- v} (P3-M5, WS E, ADR-0005 Appendix C): the {@code "send"}
 * wire node (statement kind).
 *
 * <p>Semantics via {@link ChanOps#send} (scheduler-aware park; send on a
 * closed channel panics — gc parity, already in {@code GoChan}). Send on
 * a nil channel blocks forever (gc parity): {@code ChanOps.send} cannot
 * express that (its contract requires a {@code GoChan}), so the nil case
 * parks here, in phase-3 code — no phase-2 change.
 *
 * <p>Registered on the factory via the public
 * {@code NodeFactory.registerStmtKind} hook — no Phase-1/Phase-2 change.
 *
 * <p>verifies: GG-0017 (chan slice)
 */
public final class ChanSendNode extends GoStmtNode {

    @Child
    private GoExprNode chanNode;
    @Child
    private GoExprNode valueNode;
    private final GoKind elemKind;

    private ChanSendNode(GoExprNode chanNode, GoExprNode valueNode, GoKind elemKind) {
        this.chanNode = chanNode;
        this.valueNode = valueNode;
        this.elemKind = elemKind;
    }

    @Override
    public void executeVoid(VirtualFrame frame) {
        // gc evaluation order: channel, then value. The value is read
        // kind-aware: a primitive-kind value node (e.g. an int literal)
        // does not carry its value in executeObject.
        Object ch = chanNode.executeObject(frame);
        // Value-copy at evaluation time (rev1208-a-p1-1): gc copies
        // struct/array elements into the send slot before blocking.
        Object v = ChanWire.copyForSend(elemKind, ChanWire.evalBoxed(valueNode, frame));
        if (ch == null) {
            ChanWire.parkForeverNilChannel(ChannelOp.SEND);
        }
        ChanOps.send(ChanWire.asChan(ch, "send"), v);
    }

    /**
     * Builds the node from the {@code "send"} wire node. Fields:
     * {@code chan} (channel expression), {@code value} (sent
     * expression), {@code elem} (element type-table id, for the
     * send-time value copy).
     */
    public static GoStmtNode build(Json.Object node, NodeFactory.BuildCtx ctx,
            NodeFactory factory) {
        Json.Object f = node.object("fields", "send");
        String path = "send.fields";
        GoExprNode chanNode = ChanWire.exprField(f, "chan", "send", factory, ctx);
        GoExprNode valueNode = ChanWire.exprField(f, "value", "send", factory, ctx);
        GoKind elemKind = ChanWire.sendElemKind(f, ctx, path);
        return new ChanSendNode(chanNode, valueNode, elemKind);
    }
}
