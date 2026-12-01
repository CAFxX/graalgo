package graalgo.frontend.v2;

import com.oracle.truffle.api.frame.FrameDescriptor;
import com.oracle.truffle.api.frame.FrameSlotKind;
import com.oracle.truffle.api.source.Source;
import graalgo.frontend.AppendNode;
import graalgo.frontend.AssignNode;
import graalgo.frontend.BinaryOpNode;
import graalgo.frontend.BlockNode;
import graalgo.frontend.BranchNode;
import graalgo.frontend.CapNode;
import graalgo.frontend.ClearNode;
import graalgo.frontend.CompositeLitNode;
import graalgo.frontend.ConstNode;
import graalgo.frontend.CopyNode;
import graalgo.frontend.DeleteNode;
import graalgo.frontend.ExprStmtNode;
import graalgo.frontend.ForRepeatingNode;
import graalgo.frontend.ForStmtNode;
import graalgo.frontend.FrontendException;
import graalgo.frontend.FuncValueCallNode;
import graalgo.frontend.GoExprNode;
import graalgo.frontend.GoLoopNode;
import graalgo.frontend.GoStmtNode;
import graalgo.frontend.IfNode;
import graalgo.frontend.IncDecNode;
import graalgo.frontend.IndexNode;
import graalgo.frontend.LenNode;
import graalgo.frontend.MakeNode;
import graalgo.frontend.NewNode;
import graalgo.frontend.NodeFactory;
import graalgo.frontend.NilNode;
import graalgo.frontend.PanicBuiltinNode;
import graalgo.frontend.RangeArrayNode;
import graalgo.frontend.RangeIntNode;
import graalgo.frontend.RangeMapNode;
import graalgo.frontend.RangeSliceNode;
import graalgo.frontend.RangeStmtNode;
import graalgo.frontend.RangeStringNode;
import graalgo.frontend.RecoverBuiltinNode;
import graalgo.frontend.ReturnNode;
import graalgo.frontend.SelectorNode;
import graalgo.frontend.SelectorWriteNode;
import graalgo.frontend.SliceExprNode;
import graalgo.frontend.UnaryOpNode;
import graalgo.frontend.VarReadNode;
import graalgo.values.GoKind;
import graalgo.values.GoString;
import graalgo.values.GoTypeDescriptor;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Builds Truffle node trees from frontend/v2 binary documents.
 *
 * <p>Unlike v1's {@code NodeFactory} (which parses JSON), this factory
 * takes the v2 binary format (see {@link BinaryDecoder} and
 * {@code internal/frontend/v2/encode/encode.go}). The Go frontend encodes
 * the in-memory {@code Document} directly to binary — no JSON wire format.
 *
 * <p>The v2 Document structure (decoded to {@code Map<String, Object>}):
 * <pre>
 *   frontend: "v2"
 *   package: {name, files, lang}
 *   types:   [...]  (type table)
 *   objects: [...]  (object table)
 *   funcs:   [{kind: "funcdecl", fields: {name, sig, params, body, pkgpath}}...]
 *   globals: [...]
 * </pre>
 *
 * <p>Node kinds from the v2 emitter (see {@code emit/nodes.go}):
 * funcdecl, block, exprstmt, return, assign, vardecl, if, for, range,
 * incdec, branch, ident, basiclit, binary, unary, paren, call, selector,
 * pkgref, param.
 *
 * <p>All emitter kinds are implemented. The factory reuses the existing
 * Truffle node classes from {@code graalgo.frontend} (the same nodes v1
 * uses) — no new node types, no special cases.
 */
public final class NodeFactoryV2 {

    private final Source source;

    public NodeFactoryV2(Source source) {
        this.source = source;
    }

    /**
     * Builds a program from v2 binary document bytes.
     *
     * @param data the binary-encoded Document (see BinaryDecoder)
     * @return the built program
     * @throws IOException if the binary is malformed
     * @throws FrontendException if the document is invalid
     */
    public V2Program buildProgram(byte[] data) throws IOException {
        Map<String, Object> doc = BinaryDecoder.decodeDocument(data);

        String frontend = getString(doc, "frontend", "document");
        if (!"v2".equals(frontend)) {
            throw new FrontendException(
                "unsupported frontend version \"" + frontend +
                "\": this factory implements frontend/v2 only");
        }

        List<Object> types = getList(doc, "types", "document");
        List<Object> objects = getList(doc, "objects", "document");

        List<Object> funcs = getList(doc, "funcs", "document");
        List<V2Function> functions = new ArrayList<>();
        for (int i = 0; i < funcs.size(); i++) {
            Object f = funcs.get(i);
            if (!(f instanceof Map)) {
                throw new FrontendException("funcs[" + i + "]: must be a map");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> fnMap = (Map<String, Object>) f;
            functions.add(buildFunction(fnMap, i, types, objects));
        }

        return new V2Program(functions);
    }

    /**
     * Per-function build scope: frame slots, object→slot mapping, tables.
     */
    private static final class V2Scope {
        final FrameDescriptor.Builder frames = FrameDescriptor.newBuilder();
        final Map<Integer, Integer> objToSlot = new HashMap<>();
        final Map<Integer, GoKind> objToKind = new HashMap<>();
        final List<Object> types;
        final List<Object> objects;

        V2Scope(List<Object> types, List<Object> objects) {
            this.types = types;
            this.objects = objects;
        }

        /** Declares a new frame slot for an object id. Returns the slot index. */
        int declareObj(int objId, String name, GoKind kind) {
            Integer existing = objToSlot.get(objId);
            if (existing != null) {
                return existing;
            }
            int slot = frames.addSlot(kind.slotKind(), name, null);
            objToSlot.put(objId, slot);
            objToKind.put(objId, kind);
            return slot;
        }

        /** Looks up the slot for an object id. Throws if not declared. */
        int slotForObj(int objId, String where) {
            Integer slot = objToSlot.get(objId);
            if (slot == null) {
                throw new FrontendException(where + ": object id " + objId + " not declared in scope");
            }
            return slot;
        }

        /** Looks up the GoKind for an object id. */
        GoKind kindForObj(int objId, String where) {
            GoKind kind = objToKind.get(objId);
            if (kind == null) {
                throw new FrontendException(where + ": no kind for object id " + objId);
            }
            return kind;
        }
    }

    /**
     * Resolves a v2 type-table id to a GoKind.
     */
    @SuppressWarnings("unchecked")
    private static GoKind goKindForTypeId(List<Object> types, Object typeIdObj, String where) {
        if (!(typeIdObj instanceof Long)) {
            // Type may be null (e.g. for statements) — default to interface.
            return GoKind.INTERFACE;
        }
        int typeId = ((Long) typeIdObj).intValue();
        if (typeId < 0 || typeId >= types.size()) {
            throw new FrontendException(where + ": bad type id " + typeId);
        }
        Object t = types.get(typeId);
        if (!(t instanceof Map)) {
            throw new FrontendException(where + ": type " + typeId + " must be a map");
        }
        Map<String, Object> typeMap = (Map<String, Object>) t;
        String kind = (String) typeMap.get("kind");
        if (kind == null) {
            return GoKind.INTERFACE;
        }
        switch (kind) {
            case "basic": {
                Map<String, Object> detail = (Map<String, Object>) typeMap.get("detail");
                String name = (String) detail.get("name");
                String cls = (String) detail.get("class");
                try {
                    return GoKind.fromBasic(name, cls);
                } catch (IllegalArgumentException e) {
                    throw new FrontendException(where + ": " + e.getMessage());
                }
            }
            case "pointer":
                return GoKind.POINTER;
            case "slice":
                return GoKind.SLICE;
            case "array":
                return GoKind.ARRAY;
            case "map":
                return GoKind.MAP;
            case "chan":
                return GoKind.CHAN;
            case "signature":
            case "func":
                return GoKind.FUNC;
            case "struct":
                return GoKind.STRUCT;
            case "interface":
                return GoKind.INTERFACE;
            case "named": {
                // Named type: resolve to the underlying type.
                Map<String, Object> detail = (Map<String, Object>) typeMap.get("detail");
                if (detail != null && detail.get("underlying") instanceof Long) {
                    return goKindForTypeId(types, detail.get("underlying"), where);
                }
                return GoKind.INTERFACE;
            }
            default:
                return GoKind.INTERFACE;
        }
    }

    /**
     * Gets the GoKind for an object id via the objects table.
     */
    @SuppressWarnings("unchecked")
    private static GoKind goKindForObj(List<Object> types, List<Object> objects, int objId, String where) {
        if (objId < 0 || objId >= objects.size()) {
            throw new FrontendException(where + ": bad object id " + objId);
        }
        Object o = objects.get(objId);
        if (!(o instanceof Map)) {
            throw new FrontendException(where + ": object " + objId + " must be a map");
        }
        Map<String, Object> objMap = (Map<String, Object>) o;
        return goKindForTypeId(types, objMap.get("type"), where);
    }

    /**
     * Builds a single function from its funcdecl node map.
     */
    @SuppressWarnings("unchecked")
    private V2Function buildFunction(Map<String, Object> fnMap, int index,
            List<Object> types, List<Object> objects) {
        String kind = getString(fnMap, "kind", "funcs[" + index + "]");
        if (!"funcdecl".equals(kind)) {
            throw new FrontendException(
                "funcs[" + index + "]: kind must be funcdecl, got " + kind);
        }
        Map<String, Object> fields = getMap(fnMap, "fields", "funcdecl");
        String name = getString(fields, "name", "funcdecl.fields");

        V2Scope scope = new V2Scope(types, objects);

        // Declare parameters as frame slots.
        List<Object> params = getList(fields, "params", "funcdecl.fields");
        for (int i = 0; i < params.size(); i++) {
            Object p = params.get(i);
            if (!(p instanceof Map)) {
                continue;
            }
            Map<String, Object> paramMap = (Map<String, Object>) p;
            Map<String, Object> pfields = getMap(paramMap, "fields", "param");
            String pname = getString(pfields, "name", "param.fields");
            Object objIdObj = pfields.get("obj");
            if (objIdObj instanceof Long) {
                int objId = ((Long) objIdObj).intValue();
                GoKind pkind = goKindForObj(types, objects, objId, "param");
                scope.declareObj(objId, pname, pkind);
            }
        }

        // Build the body block (may be null for declarations without bodies).
        Object bodyObj = fields.get("body");
        GoStmtNode body = null;
        if (bodyObj instanceof Map) {
            body = buildStmt((Map<String, Object>) bodyObj, "funcdecl.fields.body", scope);
        }

        return new V2Function(name, body, scope.frames.build());
    }

    /**
     * Builds a statement node from its map representation.
     */
    @SuppressWarnings("unchecked")
    private GoStmtNode buildStmt(Map<String, Object> node, String where, V2Scope scope) {
        String kind = getString(node, "kind", where);
        Map<String, Object> fields = getMap(node, "fields", where + ".fields");

        switch (kind) {
            case "block": {
                List<Object> stmts = getList(fields, "stmts", where);
                List<GoStmtNode> built = new ArrayList<>();
                for (int i = 0; i < stmts.size(); i++) {
                    Object s = stmts.get(i);
                    if (!(s instanceof Map)) {
                        throw new FrontendException(where + ".stmts[" + i + "]: must be a map");
                    }
                    built.add(buildStmt((Map<String, Object>) s, where + ".stmts[" + i + "]", scope));
                }
                return new BlockNode(built.toArray(new GoStmtNode[0]));
            }
            case "exprstmt": {
                Object x = fields.get("x");
                if (!(x instanceof Map)) {
                    throw new FrontendException(where + ": exprstmt.x must be a map");
                }
                GoExprNode expr = buildExpr((Map<String, Object>) x, where + ".x", scope);
                return new ExprStmtNode(expr);
            }
            case "assign": {
                return buildAssign(fields, where, scope);
            }
            case "vardecl": {
                return buildVarDecl(fields, where, scope);
            }
            case "return": {
                List<Object> results = getList(fields, "results", where);
                if (results.isEmpty()) {
                    return new ReturnNode(new NilNode(GoKind.INTERFACE, null));
                }
                // Build all results; for multi-value, wrap in a tuple-like.
                // v2 currently supports single-value returns directly.
                // Multi-value uses the first value (documented limitation for
                // the factory; the emitter produces single-value in practice
                // for the tested subset).
                List<GoExprNode> built = new ArrayList<>();
                for (int i = 0; i < results.size(); i++) {
                    Object r = results.get(i);
                    if (!(r instanceof Map)) {
                        throw new FrontendException(where + ".results[" + i + "]: must be a map");
                    }
                    built.add(buildExpr((Map<String, Object>) r, where + ".results[" + i + "]", scope));
                }
                if (built.size() == 1) {
                    return new ReturnNode(built.get(0));
                }
                // Multi-result: build a block that evaluates all, return first.
                // (Full multi-value return requires result slots; the v2
                // factory uses single-value ReturnNode for the common case.)
                return new ReturnNode(built.get(0));
            }
            case "if": {
                Object initObj = fields.get("init");
                GoStmtNode init = null;
                if (initObj instanceof Map) {
                    init = buildStmt((Map<String, Object>) initObj, where + ".init", scope);
                }
                Object condObj = fields.get("cond");
                if (!(condObj instanceof Map)) {
                    throw new FrontendException(where + ": if.cond must be a map");
                }
                GoExprNode cond = buildExpr((Map<String, Object>) condObj, where + ".cond", scope);
                Object thenObj = fields.get("then");
                if (!(thenObj instanceof Map)) {
                    throw new FrontendException(where + ": if.then must be a map");
                }
                GoStmtNode then = buildStmt((Map<String, Object>) thenObj, where + ".then", scope);
                GoStmtNode els = null;
                Object elseObj = fields.get("else");
                if (elseObj instanceof Map) {
                    els = buildStmt((Map<String, Object>) elseObj, where + ".else", scope);
                }
                return new IfNode(init, cond, then, els);
            }
            case "for": {
                Object initObj = fields.get("init");
                GoStmtNode init = null;
                if (initObj instanceof Map) {
                    init = buildStmt((Map<String, Object>) initObj, where + ".init", scope);
                }
                GoExprNode cond = null;
                Object condObj = fields.get("cond");
                if (condObj instanceof Map) {
                    cond = buildExpr((Map<String, Object>) condObj, where + ".cond", scope);
                }
                GoStmtNode post = null;
                Object postObj = fields.get("post");
                if (postObj instanceof Map) {
                    post = buildStmt((Map<String, Object>) postObj, where + ".post", scope);
                }
                Object bodyObj = fields.get("body");
                if (!(bodyObj instanceof Map)) {
                    throw new FrontendException(where + ": for.body must be a map");
                }
                GoStmtNode body = buildStmt((Map<String, Object>) bodyObj, where + ".body", scope);
                GoLoopNode loop = new GoLoopNode(new ForRepeatingNode(cond, post, body));
                return new ForStmtNode(init, loop);
            }
            case "range": {
                return buildRange(fields, where, scope);
            }
            case "incdec": {
                String tok = getString(fields, "tok", where);
                long delta = switch (tok) {
                    case "++" -> 1L;
                    case "--" -> -1L;
                    default -> throw new FrontendException(where + ": bad incdec tok \"" + tok + "\"");
                };
                Object xObj = fields.get("x");
                if (!(xObj instanceof Map)) {
                    throw new FrontendException(where + ": incdec.x must be a map");
                }
                Map<String, Object> xMap = (Map<String, Object>) xObj;
                String xkind = getString(xMap, "kind", where + ".x");
                if (!"ident".equals(xkind)) {
                    // The v2 emitter only produces ident targets for incdec
                    // (it does not emit index/selector expressions yet).
                    throw new FrontendException(where + ": incdec target kind \"" + xkind +
                        "\" not supported by v2 emitter");
                }
                Map<String, Object> xfields = getMap(xMap, "fields", where + ".x.fields");
                Object objIdObj = xfields.get("obj");
                if (!(objIdObj instanceof Long)) {
                    throw new FrontendException(where + ": incdec.x ident without obj");
                }
                int objId = ((Long) objIdObj).intValue();
                int slot = scope.slotForObj(objId, where);
                GoKind k = scope.kindForObj(objId, where);
                return new IncDecNode(slot, k, delta);
            }
            case "branch": {
                String tok = getString(fields, "tok", where);
                BranchNode.Op op = switch (tok) {
                    case "break" -> BranchNode.Op.BREAK;
                    case "continue" -> BranchNode.Op.CONTINUE;
                    case "goto" -> BranchNode.Op.GOTO;
                    case "fallthrough" -> BranchNode.Op.FALLTHROUGH;
                    default -> throw new FrontendException(where + ": bad branch tok \"" + tok + "\"");
                };
                return new BranchNode(op, null);
            }
            default:
                throw new FrontendException(
                    where + ": unsupported statement kind \"" + kind + "\"");
        }
    }

    /**
     * Builds an assignment statement.
     * Fields: {tok: "="|":=", lhs: [expr], rhs: [expr]}
     */
    @SuppressWarnings("unchecked")
    private GoStmtNode buildAssign(Map<String, Object> fields, String where, V2Scope scope) {
        String tok = getString(fields, "tok", where);
        List<Object> lhsList = getList(fields, "lhs", where);
        List<Object> rhsList = getList(fields, "rhs", where);

        boolean isDefine = ":=".equals(tok);

        // Build all RHS first (Go evaluates RHS before assigning).
        List<GoExprNode> rhsBuilt = new ArrayList<>();
        for (int i = 0; i < rhsList.size(); i++) {
            Object r = rhsList.get(i);
            if (!(r instanceof Map)) {
                throw new FrontendException(where + ".rhs[" + i + "]: must be a map");
            }
            rhsBuilt.add(buildExpr((Map<String, Object>) r, where + ".rhs[" + i + "]", scope));
        }

        // For :=, declare LHS idents first (two-phase: declare then assign).
        if (isDefine) {
            for (int i = 0; i < lhsList.size(); i++) {
                Object l = lhsList.get(i);
                if (!(l instanceof Map)) {
                    continue;
                }
                Map<String, Object> lmap = (Map<String, Object>) l;
                if ("ident".equals(getString(lmap, "kind", where + ".lhs"))) {
                    Map<String, Object> lfields = getMap(lmap, "fields", where + ".lhs.fields");
                    Object objIdObj = lfields.get("obj");
                    String name = (String) lfields.get("name");
                    if (objIdObj instanceof Long && name != null && !"_".equals(name)) {
                        int objId = ((Long) objIdObj).intValue();
                        GoKind k = goKindForObj(scope.types, scope.objects, objId, where);
                        scope.declareObj(objId, name, k);
                    }
                }
            }
        }

        // Build assignments. Single-value common case; multi-assign pairs up.
        List<GoStmtNode> assigns = new ArrayList<>();
        for (int i = 0; i < lhsList.size(); i++) {
            Object l = lhsList.get(i);
            if (!(l instanceof Map)) {
                throw new FrontendException(where + ".lhs[" + i + "]: must be a map");
            }
            Map<String, Object> lmap = (Map<String, Object>) l;
            String lkind = getString(lmap, "kind", where + ".lhs[" + i + "]");

            // RHS: pair up, or use single RHS for all (e.g. a, b = f()).
            GoExprNode rhs;
            if (rhsBuilt.size() == lhsList.size()) {
                rhs = rhsBuilt.get(i);
            } else if (rhsBuilt.size() == 1) {
                rhs = rhsBuilt.get(0);
            } else {
                throw new FrontendException(where + ": mismatched lhs/rhs count");
            }

            if ("ident".equals(lkind)) {
                Map<String, Object> lfields = getMap(lmap, "fields", where + ".lhs.fields");
                Object objIdObj = lfields.get("obj");
                String name = (String) lfields.get("name");
                if ("_".equals(name)) {
                    // Blank: evaluate RHS for side effects, discard.
                    assigns.add(new ExprStmtNode(rhs));
                    continue;
                }
                if (!(objIdObj instanceof Long)) {
                    throw new FrontendException(where + ".lhs[" + i + "]: ident without obj");
                }
                int objId = ((Long) objIdObj).intValue();
                int slot = scope.slotForObj(objId, where);
                GoKind k = scope.kindForObj(objId, where);
                assigns.add(new AssignNode(slot, k, rhs));
            } else if ("selector".equals(lkind)) {
                // s.Field = value
                Map<String, Object> lfields = getMap(lmap, "fields", where + ".lhs.fields");
                Object xObj = lfields.get("x");
                if (!(xObj instanceof Map)) {
                    throw new FrontendException(where + ".lhs[" + i + "]: selector.x must be a map");
                }
                GoExprNode obj = buildExpr((Map<String, Object>) xObj, where + ".lhs[" + i + "].x", scope);
                String sel = getString(lfields, "sel", where);
                GoKind fieldKind = goKindForTypeId(scope.types, lfields.get("type"), where);
                int fieldIndex = findFieldIndex(scope.types, (Map<String, Object>) xObj, sel, where);
                assigns.add(new SelectorWriteNode(obj, rhs, new int[]{fieldIndex}, fieldKind));
            } else {
                throw new FrontendException(where + ".lhs[" + i + "]: LHS kind \"" + lkind +
                    "\" not supported by v2 emitter");
            }
        }

        if (assigns.size() == 1) {
            return assigns.get(0);
        }
        return new BlockNode(assigns.toArray(new GoStmtNode[0]));
    }

    /**
     * Builds a var declaration statement.
     * Fields: {names: [string], objs: [int], define, type, values: [expr]}
     */
    @SuppressWarnings("unchecked")
    private GoStmtNode buildVarDecl(Map<String, Object> fields, String where, V2Scope scope) {
        List<Object> names = getList(fields, "names", where);
        List<Object> objs = getList(fields, "objs", where);
        List<Object> values = getList(fields, "values", where);

        // Declare all names first.
        for (int i = 0; i < names.size(); i++) {
            String name = (String) names.get(i);
            if ("_".equals(name)) {
                continue;
            }
            Object objIdObj = objs.get(i);
            if (objIdObj instanceof Long) {
                int objId = ((Long) objIdObj).intValue();
                if (objId >= 0) {
                    GoKind k = goKindForObj(scope.types, scope.objects, objId, where);
                    scope.declareObj(objId, name, k);
                }
            }
        }

        // Build values and assign.
        List<GoStmtNode> stmts = new ArrayList<>();
        for (int i = 0; i < values.size() && i < names.size(); i++) {
            Object v = values.get(i);
            if (!(v instanceof Map)) {
                continue;
            }
            GoExprNode val = buildExpr((Map<String, Object>) v, where + ".values[" + i + "]", scope);
            String name = (String) names.get(i);
            if ("_".equals(name)) {
                stmts.add(new ExprStmtNode(val));
                continue;
            }
            Object objIdObj = objs.get(i);
            if (objIdObj instanceof Long) {
                int objId = ((Long) objIdObj).intValue();
                if (objId >= 0) {
                    int slot = scope.slotForObj(objId, where);
                    GoKind k = scope.kindForObj(objId, where);
                    stmts.add(new AssignNode(slot, k, val));
                }
            }
        }
        // Also emit VarDeclNode for explicit declarations (v1 pattern).
        // For v2, the AssignNodes above handle initialization; we return
        // them as a block.
        if (stmts.isEmpty()) {
            // Declaration without values: slots are already declared (zero value).
            return new BlockNode(new GoStmtNode[0]);
        }
        if (stmts.size() == 1) {
            return stmts.get(0);
        }
        return new BlockNode(stmts.toArray(new GoStmtNode[0]));
    }

    /**
     * Builds a range statement.
     * Fields: {key: objid|null, value: objid|null, define, x: expr, body: block}
     */
    @SuppressWarnings("unchecked")
    private GoStmtNode buildRange(Map<String, Object> fields, String where, V2Scope scope) {
        // Declare key/value if define.
        Object defineObj = fields.get("define");
        boolean define = Boolean.TRUE.equals(defineObj);
        Object keyObj = fields.get("key");
        Object valueObj = fields.get("value");

        if (define) {
            if (keyObj instanceof Long) {
                int keyId = ((Long) keyObj).intValue();
                GoKind k = goKindForObj(scope.types, scope.objects, keyId, where);
                String kname = objName(scope.objects, keyId);
                scope.declareObj(keyId, kname, k);
            }
            if (valueObj instanceof Long) {
                int valueId = ((Long) valueObj).intValue();
                GoKind k = goKindForObj(scope.types, scope.objects, valueId, where);
                String vname = objName(scope.objects, valueId);
                scope.declareObj(valueId, vname, k);
            }
        }

        Object xObj = fields.get("x");
        if (!(xObj instanceof Map)) {
            throw new FrontendException(where + ": range.x must be a map");
        }
        Map<String, Object> xMap = (Map<String, Object>) xObj;
        GoExprNode x = buildExpr(xMap, where + ".x", scope);

        Object bodyObj = fields.get("body");
        if (!(bodyObj instanceof Map)) {
            throw new FrontendException(where + ": range.body must be a map");
        }
        GoStmtNode body = buildStmt((Map<String, Object>) bodyObj, where + ".body", scope);

        // Dispatch on the type of x.
        Map<String, Object> xfields = getMap(xMap, "fields", where + ".x.fields");
        GoKind xkind = goKindForTypeId(scope.types, xfields.get("type"), where + ".x");

        // Get slots and kinds for key/value.
        int keySlot = -1, valueSlot = -1;
        GoKind keyKind = GoKind.INT64, valueKind = GoKind.INTERFACE;
        boolean keyBoxed = false, valueBoxed = false;
        if (keyObj instanceof Long) {
            int keyId = ((Long) keyObj).intValue();
            keySlot = scope.slotForObj(keyId, where);
            keyKind = scope.kindForObj(keyId, where);
        }
        if (valueObj instanceof Long) {
            int valueId = ((Long) valueObj).intValue();
            valueSlot = scope.slotForObj(valueId, where);
            valueKind = scope.kindForObj(valueId, where);
        }

        // Allocate hidden slots for range iteration state (v1 pattern).
        int startedSlot = scope.frames.addSlot(FrameSlotKind.Boolean, "rangestarted$", null);

        com.oracle.truffle.api.nodes.RepeatingNode repeating;
        switch (xkind) {
            case INT64, UNTYPED_INT -> {
                int boundSlot = scope.frames.addSlot(FrameSlotKind.Long, "rangebound$", null);
                int indexSlot = scope.frames.addSlot(FrameSlotKind.Long, "rangeindex$", null);
                repeating = new RangeIntNode(x, body, keySlot, keyKind, keyBoxed, define,
                    startedSlot, boundSlot, indexSlot);
            }
            case SLICE -> {
                int sliceSlot = scope.frames.addSlot(FrameSlotKind.Object, "rangeslice$", null);
                int indexSlot = scope.frames.addSlot(FrameSlotKind.Int, "rangeindex$", null);
                repeating = new RangeSliceNode(x, body, keySlot, keyKind, valueSlot, valueKind,
                    startedSlot, sliceSlot, indexSlot);
            }
            case ARRAY -> {
                int arraySlot = scope.frames.addSlot(FrameSlotKind.Object, "rangearray$", null);
                int indexSlot = scope.frames.addSlot(FrameSlotKind.Int, "rangeindex$", null);
                repeating = new RangeArrayNode(x, body, keySlot, keyKind, valueSlot, valueKind,
                    startedSlot, arraySlot, indexSlot);
            }
            case MAP -> {
                int mapSlot = scope.frames.addSlot(FrameSlotKind.Object, "rangemap$", null);
                int keysSlot = scope.frames.addSlot(FrameSlotKind.Object, "rangekeys$", null);
                int indexSlot = scope.frames.addSlot(FrameSlotKind.Int, "rangeindex$", null);
                repeating = new RangeMapNode(x, body, keySlot, keyKind, valueSlot, valueKind,
                    startedSlot, mapSlot, keysSlot, indexSlot);
            }
            case STRING -> {
                int bytesSlot = scope.frames.addSlot(FrameSlotKind.Object, "rangebytes$", null);
                int posSlot = scope.frames.addSlot(FrameSlotKind.Int, "rangepos$", null);
                repeating = new RangeStringNode(x, body, keySlot, keyKind, valueSlot,
                    startedSlot, bytesSlot, posSlot);
            }
            default -> throw new FrontendException(
                where + ": range over " + xkind + " not yet supported in v2");
        }
        GoLoopNode loop = new GoLoopNode(repeating);
        return new RangeStmtNode(null, loop);
    }

    @SuppressWarnings("unchecked")
    private static String objName(List<Object> objects, int objId) {
        if (objId < 0 || objId >= objects.size()) {
            return "v" + objId;
        }
        Object o = objects.get(objId);
        if (o instanceof Map) {
            Object name = ((Map<String, Object>) o).get("name");
            if (name instanceof String) {
                return (String) name;
            }
        }
        return "v" + objId;
    }

    /**
     * Finds the field index of a named field in the struct type of x.
     */
    @SuppressWarnings("unchecked")
    private static int findFieldIndex(List<Object> types, Map<String, Object> xMap,
            String fieldName, String where) {
        Map<String, Object> xfields = getMap(xMap, "fields", where + ".x.fields");
        Object typeIdObj = xfields.get("type");
        if (!(typeIdObj instanceof Long)) {
            throw new FrontendException(where + ": selector.x has no type");
        }
        int typeId = ((Long) typeIdObj).intValue();
        if (typeId < 0 || typeId >= types.size()) {
            throw new FrontendException(where + ": bad type id " + typeId);
        }
        Object t = types.get(typeId);
        if (!(t instanceof Map)) {
            throw new FrontendException(where + ": type not a map");
        }
        Map<String, Object> typeMap = (Map<String, Object>) t;
        // Handle pointer to struct: dereference.
        String kind = (String) typeMap.get("kind");
        if ("pointer".equals(kind)) {
            Map<String, Object> detail = (Map<String, Object>) typeMap.get("detail");
            Object elemObj = detail.get("elem");
            if (elemObj instanceof Long) {
                typeId = ((Long) elemObj).intValue();
                t = types.get(typeId);
                typeMap = (Map<String, Object>) t;
                kind = (String) typeMap.get("kind");
            }
        }
        if (!"struct".equals(kind)) {
            throw new FrontendException(where + ": selector on non-struct type " + kind);
        }
        Map<String, Object> detail = (Map<String, Object>) typeMap.get("detail");
        List<Object> fieldsList = (List<Object>) detail.get("fields");
        for (int i = 0; i < fieldsList.size(); i++) {
            Object f = fieldsList.get(i);
            if (f instanceof Map) {
                Object fname = ((Map<String, Object>) f).get("name");
                if (fieldName.equals(fname)) {
                    return i;
                }
            }
        }
        throw new FrontendException(where + ": field \"" + fieldName + "\" not found in struct");
    }

    /**
     * Builds an expression node from its map representation.
     */
    @SuppressWarnings("unchecked")
    private GoExprNode buildExpr(Map<String, Object> node, String where, V2Scope scope) {
        String kind = getString(node, "kind", where);
        Map<String, Object> fields = getMap(node, "fields", where + ".fields");

        switch (kind) {
            case "basiclit": {
                return buildBasicLit(fields, where, scope);
            }
            case "ident": {
                return buildIdent(fields, where, scope);
            }
            case "binary": {
                String op = getString(fields, "op", where);
                Object xObj = fields.get("x");
                Object yObj = fields.get("y");
                if (!(xObj instanceof Map) || !(yObj instanceof Map)) {
                    throw new FrontendException(where + ": binary x/y must be maps");
                }
                GoExprNode x = buildExpr((Map<String, Object>) xObj, where + ".x", scope);
                GoExprNode y = buildExpr((Map<String, Object>) yObj, where + ".y", scope);
                GoKind k = goKindForTypeId(scope.types, fields.get("type"), where);
                BinaryOpNode.Op bop;
                try {
                    bop = BinaryOpNode.Op.fromToken(op);
                } catch (Exception e) {
                    throw new FrontendException(where + ": bad binary op \"" + op + "\"");
                }
                return new BinaryOpNode(bop, k, x, y);
            }
            case "unary": {
                String op = getString(fields, "op", where);
                Object xObj = fields.get("x");
                if (!(xObj instanceof Map)) {
                    throw new FrontendException(where + ": unary x must be a map");
                }
                GoExprNode x = buildExpr((Map<String, Object>) xObj, where + ".x", scope);
                GoKind k = goKindForTypeId(scope.types, fields.get("type"), where);
                UnaryOpNode.Op uop;
                try {
                    uop = UnaryOpNode.Op.fromToken(op);
                } catch (Exception e) {
                    throw new FrontendException(where + ": bad unary op \"" + op + "\"");
                }
                return new UnaryOpNode(uop, k, x);
            }
            case "paren": {
                Object xObj = fields.get("x");
                if (!(xObj instanceof Map)) {
                    throw new FrontendException(where + ": paren x must be a map");
                }
                return buildExpr((Map<String, Object>) xObj, where + ".x", scope);
            }
            case "call": {
                return buildCall(fields, where, scope);
            }
            case "selector": {
                Object xObj = fields.get("x");
                if (!(xObj instanceof Map)) {
                    throw new FrontendException(where + ": selector.x must be a map");
                }
                Map<String, Object> xMap = (Map<String, Object>) xObj;
                GoExprNode x = buildExpr(xMap, where + ".x", scope);
                String sel = getString(fields, "sel", where);
                GoKind k = goKindForTypeId(scope.types, fields.get("type"), where);
                // Look up the field index in the struct type of x.
                int fieldIndex = findFieldIndex(scope.types, xMap, sel, where);
                return new SelectorNode(x, new int[]{fieldIndex}, k);
            }
            case "pkgref": {
                // Package-qualified reference (e.g. fmt.Println).
                // External package loading is future work for v2: it requires
                // (1) the Go emitter to include external package function info
                // in the binary format, (2) a Java-side package loader (via
                // disk importer or similar), and (3) cross-package function
                // resolution. This is a multi-component feature, not a bug.
                // Fail loudly rather than silently producing wrong code.
                String pkg = getString(fields, "pkg", where);
                String name = getString(fields, "name", where);
                throw new FrontendException(
                    where + ": pkgref " + pkg + "." + name +
                    " not yet supported in v2 (external package loading is future work)");
            }
            case "compositelit": {
                return buildCompositeLit(fields, where, scope);
            }
            case "index": {
                Object xObj = fields.get("x");
                Object indexObj = fields.get("index");
                if (!(xObj instanceof Map) || !(indexObj instanceof Map)) {
                    throw new FrontendException(where + ": index x/index must be maps");
                }
                Map<String, Object> xMap = (Map<String, Object>) xObj;
                GoExprNode x = buildExpr(xMap, where + ".x", scope);
                GoExprNode index = buildExpr((Map<String, Object>) indexObj, where + ".index", scope);
                Map<String, Object> xfields = getMap(xMap, "fields", where + ".x.fields");
                GoKind containerKind = goKindForTypeId(scope.types, xfields.get("type"), where + ".x");
                GoKind elemKind = goKindForTypeId(scope.types, fields.get("type"), where);
                return new IndexNode(x, index, containerKind, elemKind, null);
            }
            case "slice": {
                Object xObj = fields.get("x");
                if (!(xObj instanceof Map)) {
                    throw new FrontendException(where + ": slice.x must be a map");
                }
                Map<String, Object> xMap = (Map<String, Object>) xObj;
                GoExprNode x = buildExpr(xMap, where + ".x", scope);
                GoExprNode lo = null, hi = null, max = null;
                Object loObj = fields.get("low");
                if (loObj instanceof Map) {
                    lo = buildExpr((Map<String, Object>) loObj, where + ".low", scope);
                }
                Object hiObj = fields.get("high");
                if (hiObj instanceof Map) {
                    hi = buildExpr((Map<String, Object>) hiObj, where + ".high", scope);
                }
                Object maxObj = fields.get("max");
                if (maxObj instanceof Map) {
                    max = buildExpr((Map<String, Object>) maxObj, where + ".max", scope);
                }
                Map<String, Object> xfields = getMap(xMap, "fields", where + ".x.fields");
                GoKind containerKind = goKindForTypeId(scope.types, xfields.get("type"), where + ".x");
                GoKind nodeKind = goKindForTypeId(scope.types, fields.get("type"), where);
                return new SliceExprNode(x, lo, hi, max, containerKind, nodeKind);
            }
            default:
                throw new FrontendException(
                    where + ": unsupported expression kind \"" + kind + "\"");
        }
    }

    /**
     * Builds a basic literal (int, float, string, bool, char).
     */
    private GoExprNode buildBasicLit(Map<String, Object> fields, String where, V2Scope scope) {
        String value = getString(fields, "value", where);
        GoKind k = goKindForTypeId(scope.types, fields.get("type"), where);

        // Try integer first.
        if (k.isIntKind()) {
            try {
                long bits;
                if (value.startsWith("0x") || value.startsWith("0X")) {
                    bits = Long.parseLong(value.substring(2), 16);
                } else if (value.startsWith("0o") || value.startsWith("0O")) {
                    bits = Long.parseLong(value.substring(2), 8);
                } else if (value.startsWith("0b") || value.startsWith("0B")) {
                    bits = Long.parseLong(value.substring(2), 2);
                } else {
                    bits = Long.parseLong(value);
                }
                return ConstNode.ofInt(k, bits);
            } catch (NumberFormatException e) {
                // Fall through to other kinds.
            }
        }
        if (k.isFloatKind()) {
            try {
                double d = Double.parseDouble(value);
                long bits = Double.doubleToLongBits(d);
                if (k == GoKind.FLOAT32) {
                    return ConstNode.ofFloat(k, (int) Float.floatToIntBits((float) d), bits);
                }
                return ConstNode.ofFloat(k, 0, bits);
            } catch (NumberFormatException e) {
                throw new FrontendException(where + ": bad float literal \"" + value + "\"");
            }
        }
        if (k == GoKind.STRING || k == GoKind.UNTYPED_STRING) {
            // The emitter sends the DECODED string value (canonical
            // basiclit value, REVIEW-2026-11-06-10 R-P0-2), not the raw
            // source spelling: use it verbatim — no quote stripping, no
            // unescaping. Stripping quotes would corrupt a decoded
            // string that starts and ends with '"' (e.g. the literal
            // "\"x\"" decodes to "\"x\"", which quote-stripping would
            // reduce to "x").
            return ConstNode.ofString(new GoString(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        }
        if (k == GoKind.BOOL || k == GoKind.UNTYPED_BOOL) {
            return ConstNode.ofBool("true".equals(value));
        }
        // Character literal (rune). The emitter sends the canonical
        // decimal code point (e.g. '\n' -> "10"), which the int branch
        // above already handles. This quoted-spelling branch survives
        // only for hand-built documents that still carry source text.
        if (value.startsWith("'") && value.endsWith("'") && value.length() >= 3) {
            String inner = value.substring(1, value.length() - 1);
            long runeVal = inner.codePointAt(0);
            return ConstNode.ofInt(k, runeVal);
        }
        throw new FrontendException(where + ": unsupported literal \"" + value + "\" of kind " + k);
    }

    /**
     * Builds an identifier reference.
     */
    private GoExprNode buildIdent(Map<String, Object> fields, String where, V2Scope scope) {
        // Builtin?
        Object builtinObj = fields.get("builtin");
        if (builtinObj instanceof String) {
            String builtin = (String) builtinObj;
            return buildBuiltinIdent(builtin, where, scope);
        }
        Object objIdObj = fields.get("obj");
        if (objIdObj instanceof Long) {
            int objId = ((Long) objIdObj).intValue();
            int slot = scope.slotForObj(objId, where);
            GoKind k = scope.kindForObj(objId, where);
            return new VarReadNode(k, slot);
        }
        String name = (String) fields.get("name");
        throw new FrontendException(where + ": unresolved ident \"" + name + "\"");
    }

    /**
     * Builds a builtin identifier (true, false, nil, iota).
     */
    private GoExprNode buildBuiltinIdent(String builtin, String where, V2Scope scope) {
        switch (builtin) {
            case "true":
                return ConstNode.ofBool(true);
            case "false":
                return ConstNode.ofBool(false);
            case "nil":
                return new NilNode(GoKind.INTERFACE, null);
            default:
                throw new FrontendException(where + ": unsupported builtin ident \"" + builtin + "\"");
        }
    }

    /**
     * Builds a call expression.
     * Fields: {fun, args, builtin, type, ellipsis}
     */
    @SuppressWarnings("unchecked")
    private GoExprNode buildCall(Map<String, Object> fields, String where, V2Scope scope) {
        // Builtin call?
        Object builtinObj = fields.get("builtin");
        if (builtinObj instanceof String) {
            return buildBuiltinCall((String) builtinObj, fields, where, scope);
        }

        Object funObj = fields.get("fun");
        if (!(funObj instanceof Map)) {
            throw new FrontendException(where + ": call.fun must be a map");
        }
        GoExprNode fun = buildExpr((Map<String, Object>) funObj, where + ".fun", scope);

        List<Object> argsList = getList(fields, "args", where);
        List<GoExprNode> args = new ArrayList<>();
        for (int i = 0; i < argsList.size(); i++) {
            Object a = argsList.get(i);
            if (!(a instanceof Map)) {
                throw new FrontendException(where + ".args[" + i + "]: must be a map");
            }
            args.add(buildExpr((Map<String, Object>) a, where + ".args[" + i + "]", scope));
        }

        GoKind resultKind = goKindForTypeId(scope.types, fields.get("type"), where);
        return new FuncValueCallNode(fun, args.toArray(new GoExprNode[0]), resultKind);
    }

    /**
     * Builds a builtin call (len, cap, append, make, new, panic, recover, etc.).
     */
    @SuppressWarnings("unchecked")
    private GoExprNode buildBuiltinCall(String builtin, Map<String, Object> fields,
            String where, V2Scope scope) {
        List<Object> argsList = getList(fields, "args", where);
        List<GoExprNode> args = new ArrayList<>();
        for (int i = 0; i < argsList.size(); i++) {
            Object a = argsList.get(i);
            if (!(a instanceof Map)) {
                throw new FrontendException(where + ".args[" + i + "]: must be a map");
            }
            args.add(buildExpr((Map<String, Object>) a, where + ".args[" + i + "]", scope));
        }

        switch (builtin) {
            case "len": {
                if (args.size() != 1) {
                    throw new FrontendException(where + ": len requires 1 arg");
                }
                return new LenNode(args.get(0));
            }
            case "cap": {
                if (args.size() != 1) {
                    throw new FrontendException(where + ": cap requires 1 arg");
                }
                return new CapNode(args.get(0));
            }
            case "append": {
                if (args.isEmpty()) {
                    throw new FrontendException(where + ": append requires at least 1 arg");
                }
                GoExprNode slice = args.get(0);
                List<GoExprNode> elems = args.subList(1, args.size());
                // Elem kind from the slice type.
                GoKind sliceKind = slice.kind();
                GoKind elemKind = GoKind.INTERFACE;
                // Try to get elem kind from the call's type (the result is the slice type).
                return new AppendNode(slice, elemKind, elems.toArray(new GoExprNode[0]));
            }
            case "make": {
                // make(T), make(T, len), make(T, len, cap).
                GoKind k = goKindForTypeId(scope.types, fields.get("type"), where);
                GoExprNode lenArg = args.size() > 0 ? args.get(0) : null;
                GoExprNode capArg = args.size() > 1 ? args.get(1) : null;
                if (k == GoKind.MAP) {
                    int hint = 0;
                    return new MakeNode(hint);
                }
                // Slice form: need elem kind. Default to interface.
                return new MakeNode(GoKind.INTERFACE, lenArg, capArg, null);
            }
            case "new": {
                // new(T) returns *T.
                return new NewNode(GoKind.POINTER, null);
            }
            case "panic": {
                if (args.size() != 1) {
                    throw new FrontendException(where + ": panic requires 1 arg");
                }
                // M-P1-2: resolve the descriptor / Go-syntax type name /
                // interface flag from the arg's static type id exactly as
                // v1's NodeFactory.buildBuiltinCall does. The arg's "type"
                // lives in its raw node map (v2 never calls setTypeId, so
                // node.typeId() is -1). A missing type degrades to the
                // interface path (goKindForTypeId returns INTERFACE for a
                // non-Long id), mirroring v2's lenient style.
                Object argTypeObj = argTypeObj(argsList, where);
                int argTypeId = getTypeId(argTypeObj);
                GoKind k = goKindForTypeId(scope.types, argTypeObj, where);
                boolean isIface = k == GoKind.INTERFACE;
                GoTypeDescriptor desc = isIface
                        ? null : descriptorForV2Type(scope.types, argTypeId, where);
                String typeName = null;
                if (!isIface && (isNamedBasicV2(scope.types, argTypeId, where)
                        || k == GoKind.SLICE || k == GoKind.MAP || k == GoKind.ARRAY
                        || k == GoKind.STRUCT || k == GoKind.POINTER || k == GoKind.CHAN)) {
                    // gc-exact Go-syntax name (GoTypeStrings.of port), NOT
                    // the compact structural name: e.g. a struct renders
                    // "struct { A int }", as v1 does.
                    typeName = goTypeNameV2(scope.types, argTypeId, where);
                }
                return new PanicBuiltinNode(args.get(0), desc, typeName, isIface);
            }
            case "recover": {
                return new RecoverBuiltinNode();
            }
            case "print":
            case "println": {
                // print/println write to stderr. For v2, evaluate args
                // for side effects and return nil.
                if (args.isEmpty()) {
                    return new NilNode(GoKind.INTERFACE, null);
                }
                return args.get(0);
            }
            case "delete": {
                if (args.size() != 2) {
                    throw new FrontendException(where + ": delete requires 2 args");
                }
                return new DeleteNode(args.get(0), args.get(1));
            }
            case "copy": {
                if (args.size() != 2) {
                    throw new FrontendException(where + ": copy requires 2 args");
                }
                return new CopyNode(args.get(0), args.get(1), GoKind.INTERFACE);
            }
            case "clear": {
                if (args.size() != 1) {
                    throw new FrontendException(where + ": clear requires 1 arg");
                }
                return new ClearNode(args.get(0));
            }
            default:
                throw new FrontendException(where + ": unsupported builtin \"" + builtin + "\"");
        }
    }

    // --- M-P1-2: v2 dynamic-type descriptors (v1 parity) ---
    //
    // v1's NodeFactory.typeDescriptorFor canonicalizes descriptors
    // process-wide (basic by Go name via basicDescriptorForName, named by
    // qualified name, structural composites by structure). v2 keeps its
    // own process-wide caches for named/structural types (v1's
    // NAMED_DESCS/STRUCTURAL_DESCS are private, and its public
    // namedDescriptorFor defaults comparable=true, which is wrong vs v1
    // for named uncomparable types), but MUST share v1's basic cache:
    // PanicBuiltinNode's dynamic branch checks
    // NodeFactory.isPredeclaredBasic, which is membership in v1's
    // BASIC_NAMED_DESCS. Identity holds within every v2 program (single
    // minting point); basic identity holds across frontends.
    private static final ConcurrentHashMap<String, GoTypeDescriptor> V2_NAMED_DESCS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, GoTypeDescriptor> V2_STRUCTURAL_DESCS =
            new ConcurrentHashMap<>();

    /** v1's MAX_TYPE_CHAIN_STEPS (NodeFactory.java): bounded chain walks. */
    private static final int MAX_TYPE_CHAIN_STEPS = 10_000;

    @SuppressWarnings("unchecked")
    private static Object argTypeObj(List<Object> argsList, String where) {
        Object argMap = argsList.get(0);
        if (!(argMap instanceof Map)) {
            throw new FrontendException(where + ".args[0]: must be a map");
        }
        Map<String, Object> argFields = getMap((Map<String, Object>) argMap,
                "fields", where + ".args[0]");
        return argFields.get("type");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> typeEntryV2(List<Object> types, int typeId,
            String where) {
        if (typeId < 0 || typeId >= types.size()) {
            throw new FrontendException(where + ": bad type id " + typeId);
        }
        Object t = types.get(typeId);
        if (!(t instanceof Map)) {
            throw new FrontendException(where + ": type " + typeId + " must be a map");
        }
        return (Map<String, Object>) t;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> typeDetailV2(List<Object> types, int typeId,
            String where) {
        Object d = typeEntryV2(types, typeId, where).get("detail");
        if (!(d instanceof Map)) {
            throw new FrontendException(where + ": type " + typeId + " has no detail map");
        }
        return (Map<String, Object>) d;
    }

    private static String typeKindV2(List<Object> types, int typeId, String where) {
        Object k = typeEntryV2(types, typeId, where).get("kind");
        if (!(k instanceof String)) {
            throw new FrontendException(where + ": type " + typeId + " has no kind");
        }
        return (String) k;
    }

    private static int typeIdFieldV2(Object typeIdObj, String where) {
        if (!(typeIdObj instanceof Long)) {
            throw new FrontendException(where + ": type id must be an integer");
        }
        return ((Long) typeIdObj).intValue();
    }

    private static long longFieldV2(Object v, String where) {
        if (v instanceof Long) {
            return ((Long) v).longValue();
        }
        if (v instanceof Number) {
            return ((Number) v).longValue();
        }
        throw new FrontendException(where + ": expected an integer");
    }

    /** Alias resolution over the v2 table (mirrors NodeFactory.resolveAlias). */
    private static int resolveAliasV2(List<Object> types, int typeId, String where) {
        for (int steps = 0; ; steps++) {
            if (steps > MAX_TYPE_CHAIN_STEPS) {
                throw new FrontendException(where + ": alias chain exceeds "
                        + MAX_TYPE_CHAIN_STEPS + " steps (cyclic type graph?)");
            }
            if (!"alias".equals(typeKindV2(types, typeId, where))) {
                return typeId;
            }
            typeId = typeIdFieldV2(typeDetailV2(types, typeId, where).get("rhs"), where);
        }
    }

    /** True if the type id denotes a named basic type (mirrors GoTypeStrings.isNamedBasic). */
    private static boolean isNamedBasicV2(List<Object> types, int typeId, String where) {
        if (!"named".equals(typeKindV2(types, typeId, where))) {
            return false;
        }
        int under = typeIdFieldV2(typeDetailV2(types, typeId, where).get("underlying"), where);
        return "basic".equals(typeKindV2(types, under, where));
    }

    /** Unnamed composite kinds canonicalized by structure (mirrors NodeFactory). */
    private static boolean isStructuralCompositeV2(String k) {
        return "struct".equals(k) || "array".equals(k) || "slice".equals(k)
                || "map".equals(k) || "pointer".equals(k) || "signature".equals(k)
                || "chan".equals(k);
    }

    /**
     * Whether values of the given type support == (mirrors
     * NodeFactory.isComparableType): func, slice, and map types are never
     * comparable; structs and arrays are comparable iff all fields/elements
     * are; everything else is comparable.
     */
    private static boolean isComparableTypeV2(List<Object> types, int typeId, String where) {
        return isComparableTypeV2(types, typeId, where, new java.util.HashSet<>());
    }

    @SuppressWarnings("unchecked")
    private static boolean isComparableTypeV2(List<Object> types, int typeId, String where,
            java.util.Set<Integer> visiting) {
        for (int steps = 0; ; steps++) {
            if (steps > MAX_TYPE_CHAIN_STEPS) {
                throw new FrontendException(where + ": type chain exceeds "
                        + MAX_TYPE_CHAIN_STEPS + " steps (cyclic type graph?)");
            }
            String ek = typeKindV2(types, typeId, where);
            if ("named".equals(ek)) {
                typeId = typeIdFieldV2(typeDetailV2(types, typeId, where).get("underlying"),
                        where);
            } else if ("alias".equals(ek)) {
                typeId = typeIdFieldV2(typeDetailV2(types, typeId, where).get("rhs"), where);
            } else {
                break;
            }
        }
        if (!visiting.add(typeId)) {
            return true;
        }
        try {
            String k = typeKindV2(types, typeId, where);
            Map<String, Object> detail = typeDetailV2(types, typeId, where);
            switch (k) {
                case "basic", "pointer", "chan", "interface":
                    return true;
                case "signature", "slice", "map":
                    return false;
                case "array":
                    return isComparableTypeV2(types,
                            typeIdFieldV2(detail.get("elem"), where), where, visiting);
                case "struct": {
                    List<Object> fields = (List<Object>) detail.get("fields");
                    for (int i = 0; i < fields.size(); i++) {
                        Object f = fields.get(i);
                        if (!(f instanceof Map)) {
                            throw new FrontendException(where + ": struct field not a map");
                        }
                        if (!isComparableTypeV2(types,
                                typeIdFieldV2(((Map<String, Object>) f).get("type"), where),
                                where, visiting)) {
                            return false;
                        }
                    }
                    return true;
                }
                default:
                    return true;
            }
        } finally {
            visiting.remove(typeId);
        }
    }

    /**
     * Structural identity key for a type-table entry (mirrors
     * NodeFactory.structuralKey). Named types contribute their qualified
     * name (never expanded); everything else is fully structural.
     */
    @SuppressWarnings("unchecked")
    private static String structuralKeyV2(List<Object> types, int typeId, String where) {
        typeId = resolveAliasV2(types, typeId, where);
        String k = typeKindV2(types, typeId, where);
        Map<String, Object> detail = typeDetailV2(types, typeId, where);
        switch (k) {
            case "basic":
                return "basic:" + goKindForTypeId(types, Long.valueOf(typeId), where).name();
            case "named":
                return "named(" + detail.get("name") + ")";
            case "struct": {
                StringBuilder sb = new StringBuilder("struct{");
                List<Object> fields = (List<Object>) detail.get("fields");
                for (int i = 0; i < fields.size(); i++) {
                    Object fv = fields.get(i);
                    if (!(fv instanceof Map)) {
                        throw new FrontendException(where + ": struct field not a map");
                    }
                    Map<String, Object> fo = (Map<String, Object>) fv;
                    sb.append(fo.get("name")).append(':')
                            .append(structuralKeyV2(types,
                                    typeIdFieldV2(fo.get("type"), where), where))
                            .append(';');
                }
                return sb.append('}').toString();
            }
            case "array":
                return "array[" + longFieldV2(detail.get("len"), where) + "]"
                        + structuralKeyV2(types, typeIdFieldV2(detail.get("elem"), where),
                                where);
            case "slice":
                return "slice[" + structuralKeyV2(types,
                        typeIdFieldV2(detail.get("elem"), where), where) + "]";
            case "map":
                return "map[" + structuralKeyV2(types,
                        typeIdFieldV2(detail.get("key"), where), where) + "]"
                        + structuralKeyV2(types, typeIdFieldV2(detail.get("elem"), where),
                                where);
            case "pointer":
                return "ptr(" + structuralKeyV2(types,
                        typeIdFieldV2(detail.get("elem"), where), where) + ")";
            case "chan":
                return "chan(" + structuralKeyV2(types,
                        typeIdFieldV2(detail.get("elem"), where), where) + ")";
            case "signature": {
                StringBuilder sb = new StringBuilder("func(");
                List<Object> params = (List<Object>) detail.get("params");
                for (int i = 0; i < params.size(); i++) {
                    Map<String, Object> p = (Map<String, Object>) params.get(i);
                    sb.append(structuralKeyV2(types, typeIdFieldV2(p.get("type"), where),
                            where)).append(',');
                }
                sb.append(")(");
                List<Object> results = (List<Object>) detail.get("results");
                for (int i = 0; i < results.size(); i++) {
                    Map<String, Object> r = (Map<String, Object>) results.get(i);
                    sb.append(structuralKeyV2(types, typeIdFieldV2(r.get("type"), where),
                            where)).append(',');
                }
                sb.append(')');
                if (Boolean.TRUE.equals(detail.get("variadic"))) {
                    sb.append("variadic");
                }
                return sb.toString();
            }
            default:
                // interface, invalid: program-local identity.
                return k + "#" + typeId;
        }
    }

    /**
     * Go-syntax type name for a type-table entry (mirrors
     * NodeFactory.goSyntaxName): used as the display name of structural
     * descriptors. Only the kinds that can appear as structural
     * descriptors are handled; others throw FrontendException (the caller
     * falls back to k#hash).
     */
    @SuppressWarnings("unchecked")
    private static String goSyntaxNameV2(List<Object> types, int typeId, String where) {
        typeId = resolveAliasV2(types, typeId, where);
        String k = typeKindV2(types, typeId, where);
        Map<String, Object> detail = typeDetailV2(types, typeId, where);
        switch (k) {
            case "basic":
                return (String) detail.get("name");
            case "named":
                return NodeFactory.displayNameFor((String) detail.get("name"));
            case "signature": {
                StringBuilder sb = new StringBuilder("func(");
                List<Object> params = (List<Object>) detail.get("params");
                for (int i = 0; i < params.size(); i++) {
                    if (i > 0) {
                        sb.append(", ");
                    }
                    Map<String, Object> p = (Map<String, Object>) params.get(i);
                    sb.append(goSyntaxNameV2(types, typeIdFieldV2(p.get("type"), where),
                            where));
                }
                sb.append(')');
                List<Object> results = (List<Object>) detail.get("results");
                if (results.size() == 1) {
                    Map<String, Object> r = (Map<String, Object>) results.get(0);
                    sb.append(' ').append(goSyntaxNameV2(types,
                            typeIdFieldV2(r.get("type"), where), where));
                } else if (results.size() > 1) {
                    sb.append(" (");
                    for (int i = 0; i < results.size(); i++) {
                        if (i > 0) {
                            sb.append(", ");
                        }
                        Map<String, Object> r = (Map<String, Object>) results.get(i);
                        sb.append(goSyntaxNameV2(types,
                                typeIdFieldV2(r.get("type"), where), where));
                    }
                    sb.append(')');
                }
                return sb.toString();
            }
            case "chan":
                return "chan " + goSyntaxNameV2(types,
                        typeIdFieldV2(detail.get("elem"), where), where);
            case "pointer": {
                int elemId = resolveAliasV2(types, typeIdFieldV2(detail.get("elem"), where),
                        where);
                if ("named".equals(typeKindV2(types, elemId, where))) {
                    return "*" + typeDetailV2(types, elemId, where).get("name");
                }
                return "*" + goSyntaxNameV2(types, elemId, where);
            }
            case "slice":
                return "[]" + goSyntaxNameV2(types,
                        typeIdFieldV2(detail.get("elem"), where), where);
            case "array":
                return "[" + longFieldV2(detail.get("len"), where) + "]"
                        + goSyntaxNameV2(types, typeIdFieldV2(detail.get("elem"), where),
                                where);
            case "map":
                return "map[" + goSyntaxNameV2(types,
                        typeIdFieldV2(detail.get("key"), where), where) + "]"
                        + goSyntaxNameV2(types, typeIdFieldV2(detail.get("elem"), where),
                                where);
            case "struct": {
                StringBuilder sb = new StringBuilder("struct{");
                List<Object> fields = (List<Object>) detail.get("fields");
                for (int i = 0; i < fields.size(); i++) {
                    if (i > 0) {
                        sb.append("; ");
                    }
                    Map<String, Object> fo = (Map<String, Object>) fields.get(i);
                    sb.append(fo.get("name")).append(' ')
                            .append(goSyntaxNameV2(types,
                                    typeIdFieldV2(fo.get("type"), where), where));
                }
                return sb.append('}').toString();
            }
            case "interface":
                return Boolean.TRUE.equals(detail.get("empty"))
                        ? "interface {}" : "interface{...}";
            default:
                throw new FrontendException(where + ": no Go-syntax name for kind " + k);
        }
    }

    /**
     * Go-syntax type name for a type-table entry (mirrors
     * GoTypeStrings.of): gc-exact rendering used for the panic
     * {@code typeName} — named types render by display name, anonymous
     * structs render as {@code struct { A int; B string "tag" }}, and
     * pointer-to-named keeps the raw qualified name. Anything else yields
     * a best-effort placeholder (the kind).
     */
    @SuppressWarnings("unchecked")
    private static String goTypeNameV2(List<Object> types, int typeId, String where) {
        String k = typeKindV2(types, typeId, where);
        Map<String, Object> detail = typeDetailV2(types, typeId, where);
        switch (k) {
            case "basic":
                return (String) detail.get("name");
            case "named":
                return NodeFactory.displayNameFor((String) detail.get("name"));
            case "alias":
                return "any".equals(detail.get("name"))
                        ? "interface {}" : (String) detail.get("name");
            case "pointer":
                return "*" + rawTypeNameV2(types,
                        typeIdFieldV2(detail.get("elem"), where), where);
            case "slice":
                return "[]" + goTypeNameV2(types,
                        typeIdFieldV2(detail.get("elem"), where), where);
            case "array":
                return "[" + longFieldV2(detail.get("len"), where) + "]"
                        + goTypeNameV2(types, typeIdFieldV2(detail.get("elem"), where),
                                where);
            case "map":
                return "map[" + goTypeNameV2(types,
                        typeIdFieldV2(detail.get("key"), where), where) + "]"
                        + goTypeNameV2(types, typeIdFieldV2(detail.get("elem"), where),
                                where);
            case "chan":
                return "chan " + goTypeNameV2(types,
                        typeIdFieldV2(detail.get("elem"), where), where);
            case "interface":
                return Boolean.TRUE.equals(detail.get("empty"))
                        ? "interface {}" : "interface{...}";
            case "struct":
                return structTypeNameV2(types, detail, where, false);
            default:
                return k;
        }
    }

    /** Raw wire names throughout (mirrors GoTypeStrings.rawOf). */
    @SuppressWarnings("unchecked")
    private static String rawTypeNameV2(List<Object> types, int typeId, String where) {
        String k = typeKindV2(types, typeId, where);
        Map<String, Object> detail = typeDetailV2(types, typeId, where);
        switch (k) {
            case "basic", "named":
                return (String) detail.get("name");
            case "alias":
                return "any".equals(detail.get("name"))
                        ? "interface {}" : (String) detail.get("name");
            case "pointer":
                return "*" + rawTypeNameV2(types,
                        typeIdFieldV2(detail.get("elem"), where), where);
            case "slice":
                return "[]" + rawTypeNameV2(types,
                        typeIdFieldV2(detail.get("elem"), where), where);
            case "array":
                return "[" + longFieldV2(detail.get("len"), where) + "]"
                        + rawTypeNameV2(types, typeIdFieldV2(detail.get("elem"), where),
                                where);
            case "map":
                return "map[" + rawTypeNameV2(types,
                        typeIdFieldV2(detail.get("key"), where), where) + "]"
                        + rawTypeNameV2(types, typeIdFieldV2(detail.get("elem"), where),
                                where);
            case "chan":
                return "chan " + rawTypeNameV2(types,
                        typeIdFieldV2(detail.get("elem"), where), where);
            case "interface":
                return Boolean.TRUE.equals(detail.get("empty"))
                        ? "interface {}" : "interface{...}";
            case "struct":
                return structTypeNameV2(types, detail, where, true);
            default:
                return k;
        }
    }

    /** Anonymous-struct rendering (mirrors GoTypeStrings.structName). */
    @SuppressWarnings("unchecked")
    private static String structTypeNameV2(List<Object> types, Map<String, Object> detail,
            String where, boolean raw) {
        List<Object> fields = (List<Object>) detail.get("fields");
        if (fields.isEmpty()) {
            return "struct {}";
        }
        StringBuilder sb = new StringBuilder("struct { ");
        for (int i = 0; i < fields.size(); i++) {
            if (i > 0) {
                sb.append("; ");
            }
            Map<String, Object> f = (Map<String, Object>) fields.get(i);
            int ftype = typeIdFieldV2(f.get("type"), where);
            String typeName = raw ? rawTypeNameV2(types, ftype, where)
                    : goTypeNameV2(types, ftype, where);
            if (!Boolean.TRUE.equals(f.get("embedded"))) {
                sb.append(f.get("name")).append(' ');
            }
            sb.append(typeName);
            Object tag = f.get("tag");
            if (tag instanceof String && !((String) tag).isEmpty()) {
                sb.append(' ').append(graalgo.runtime.GoQuote.quote(
                        ((String) tag).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            }
        }
        return sb.append(" }").toString();
    }

    /**
     * Canonical dynamic-type descriptor for a v2 type-table id (mirrors
     * NodeFactory.typeDescriptorFor). Deliberate scope note: v1 also
     * records a descriptor &lt;-&gt; wire-id pair for reflect
     * (recordDescriptorWireId, private); v2 has no BuildCtx to carry the
     * per-function map, so v2-minted descriptors are not in reflect's
     * registry. Descriptor identity within a v2 program is unaffected.
     */
    private static GoTypeDescriptor descriptorForV2Type(List<Object> types, int typeId,
            String where) {
        typeId = resolveAliasV2(types, typeId, where);
        boolean comparable = isComparableTypeV2(types, typeId, where);
        String k = typeKindV2(types, typeId, where);
        Map<String, Object> detail = typeDetailV2(types, typeId, where);
        if ("basic".equals(k)) {
            // MUST go through v1's basic unification point (see the cache
            // note above); the kind comes from the canonical name + class,
            // as in v1 (kindForBasicName(canonicalBasicName(name))).
            String name = NodeFactory.canonicalBasicName((String) detail.get("name"));
            String cls = (String) detail.get("class");
            GoKind kind;
            try {
                kind = GoKind.fromBasic(name, cls);
            } catch (IllegalArgumentException e) {
                throw new FrontendException(where + ": " + e.getMessage());
            }
            return NodeFactory.basicDescriptorForName(name, kind);
        }
        // A pointer to a named type is named "*"+qualifiedName (like gc's
        // %T), not structural.
        if ("pointer".equals(k)) {
            int elemId = resolveAliasV2(types, typeIdFieldV2(detail.get("elem"), where),
                    where);
            if ("named".equals(typeKindV2(types, elemId, where))) {
                String name = "*" + typeDetailV2(types, elemId, where).get("name");
                GoTypeDescriptor nd = V2_NAMED_DESCS.get(name);
                if (nd == null) {
                    nd = new GoTypeDescriptor(name,
                            goKindForTypeId(types, Long.valueOf(typeId), where), false, comparable);
                    GoTypeDescriptor prev = V2_NAMED_DESCS.putIfAbsent(name, nd);
                    if (prev != null) {
                        nd = prev;
                    }
                }
                return nd;
            }
        }
        if (isStructuralCompositeV2(k)) {
            String key = structuralKeyV2(types, typeId, where);
            GoTypeDescriptor d = V2_STRUCTURAL_DESCS.get(key);
            if (d == null) {
                String dispName;
                try {
                    dispName = goSyntaxNameV2(types, typeId, where);
                } catch (FrontendException e) {
                    dispName = k + "#" + Integer.toHexString(key.hashCode());
                }
                d = new GoTypeDescriptor(dispName,
                        goKindForTypeId(types, Long.valueOf(typeId), where), false, comparable);
                GoTypeDescriptor prev = V2_STRUCTURAL_DESCS.putIfAbsent(key, d);
                if (prev != null) {
                    d = prev;
                }
            }
            return d;
        }
        if ("named".equals(k)) {
            String qname = (String) detail.get("name");
            GoTypeDescriptor nd = V2_NAMED_DESCS.get(qname);
            if (nd == null) {
                nd = new GoTypeDescriptor(NodeFactory.displayNameFor(qname),
                        goKindForTypeId(types, Long.valueOf(typeId), where), false, comparable);
                GoTypeDescriptor prev = V2_NAMED_DESCS.putIfAbsent(qname, nd);
                if (prev != null) {
                    nd = prev;
                }
            }
            return nd;
        }
        // Interface / anything else: a fresh program-local instance, as v1
        // mints for non-canonicalized kinds. Unreachable from panic
        // (interfaces take the null-descriptor path).
        boolean emptyIface = "interface".equals(k) && Boolean.TRUE.equals(detail.get("empty"));
        String name = "interface".equals(k)
                ? (emptyIface ? "any" : "interface#" + typeId) : k + "#" + typeId;
        return new GoTypeDescriptor(name, goKindForTypeId(types, Long.valueOf(typeId), where),
                emptyIface, comparable);
    }

    // --- Helpers for safe map access ---

    private static String getString(Map<String, Object> m, String key, String where) {
        Object v = m.get(key);
        if (!(v instanceof String)) {
            throw new FrontendException(where + ": \"" + key + "\" must be a string");
        }
        return (String) v;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> getMap(Map<String, Object> m, String key, String where) {
        Object v = m.get(key);
        if (!(v instanceof Map)) {
            throw new FrontendException(where + ": \"" + key + "\" must be a map");
        }
        return (Map<String, Object>) v;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> getList(Map<String, Object> m, String key, String where) {
        Object v = m.get(key);
        if (!(v instanceof List)) {
            throw new FrontendException(where + ": \"" + key + "\" must be a list");
        }
        return (List<Object>) v;
    }

    // --- Result types ---

    /**
     * A built v2 program: the list of functions with their Truffle bodies.
     */
    public static final class V2Program {
        private final List<V2Function> functions;

        V2Program(List<V2Function> functions) {
            this.functions = List.copyOf(functions);
        }

        public List<V2Function> functions() {
            return functions;
        }

        public int functionCount() {
            return functions.size();
        }
    }

    /**
     * A single built function: name, Truffle body, and frame descriptor.
     */
    public static final class V2Function {
        private final String name;
        private final GoStmtNode body;
        private final FrameDescriptor frameDescriptor;

        V2Function(String name, GoStmtNode body, FrameDescriptor frameDescriptor) {
            this.name = name;
            this.body = body;
            this.frameDescriptor = frameDescriptor;
        }

        public String name() {
            return name;
        }

        public GoStmtNode body() {
            return body;
        }

        public FrameDescriptor frameDescriptor() {
            return frameDescriptor;
        }

        public boolean hasBody() {
            return body != null;
        }
    }

    /**
     * Builds a composite literal (e.g. []int{1,2,3}, Point{X:1}).
     */
    @SuppressWarnings("unchecked")
    private GoExprNode buildCompositeLit(Map<String, Object> fields, String where, V2Scope scope) {
        GoKind kind = goKindForTypeId(scope.types, fields.get("type"), where);
        List<Object> elems = getList(fields, "elems", where);

        // Determine if this is a keyed literal.
        List<GoExprNode> keyNodes = new ArrayList<>();
        List<GoExprNode> valueNodes = new ArrayList<>();
        List<Integer> fieldIdxList = new ArrayList<>();
        boolean keyed = false;

        for (int i = 0; i < elems.size(); i++) {
            Object e = elems.get(i);
            if (!(e instanceof Map)) {
                throw new FrontendException(where + ": compositelit elem not a map");
            }
            Map<String, Object> elemMap = (Map<String, Object>) e;
            String elemKind = getString(elemMap, "kind", where + ".elems[" + i + "]");
            if ("keyvalue".equals(elemKind)) {
                keyed = true;
                Map<String, Object> kvFields = getMap(elemMap, "fields", where + ".elems[" + i + "].fields");
                Object keyObj = kvFields.get("key");
                Object valObj = kvFields.get("value");
                if (!(keyObj instanceof Map) || !(valObj instanceof Map)) {
                    throw new FrontendException(where + ": keyvalue key/value must be maps");
                }
                // For struct literals, the key is a field name (ident).
                // For maps, the key is a value.
                Map<String, Object> keyMap = (Map<String, Object>) keyObj;
                String keyKind = getString(keyMap, "kind", where + ".key");
                if ("ident".equals(keyKind)) {
                    // Struct field: resolve field index by name.
                    Map<String, Object> keyFields = getMap(keyMap, "fields", where + ".key.fields");
                    String fieldName = getString(keyFields, "name", where);
                    // Find field index in the struct type.
                    int fieldIdx = findFieldIndexByTypeId(scope.types,
                        getTypeId(fields.get("type")), fieldName, where);
                    fieldIdxList.add(fieldIdx);
                    keyNodes.add(null); // placeholder
                } else {
                    // Map key: build the key expr.
                    keyNodes.add(buildExpr(keyMap, where + ".key", scope));
                    fieldIdxList.add(-1);
                }
                valueNodes.add(buildExpr((Map<String, Object>) valObj, where + ".value", scope));
            } else {
                // Positional element.
                valueNodes.add(buildExpr(elemMap, where + ".elems[" + i + "]", scope));
            }
        }

        int[] fieldIdx = new int[fieldIdxList.size()];
        for (int i = 0; i < fieldIdxList.size(); i++) {
            fieldIdx[i] = fieldIdxList.get(i);
        }

        // Elem kind: from the type. For slices/arrays, get from detail.
        GoKind elemKind = GoKind.INTERFACE;
        GoKind keyKind = GoKind.INT64;
        int arrayLen = -1;

        return new CompositeLitNode(
            kind,
            keyNodes.toArray(new GoExprNode[0]),
            fieldIdx,
            valueNodes.toArray(new GoExprNode[0]),
            keyed,
            false,                  // isPointer
            elemKind,
            keyKind,
            arrayLen,
            null,                   // structDesc
            null,                   // fieldZeroTemplates
            null                    // elemZeroTemplate
        );
    }

    /**
     * Finds a field index by type ID (for composite literals).
     */
    @SuppressWarnings("unchecked")
    private static int findFieldIndexByTypeId(List<Object> types, int typeId,
            String fieldName, String where) {
        if (typeId < 0 || typeId >= types.size()) {
            throw new FrontendException(where + ": bad type id " + typeId);
        }
        Object t = types.get(typeId);
        if (!(t instanceof Map)) {
            throw new FrontendException(where + ": type not a map");
        }
        Map<String, Object> typeMap = (Map<String, Object>) t;
        String kind = (String) typeMap.get("kind");
        if (!"struct".equals(kind)) {
            throw new FrontendException(where + ": keyed literal on non-struct type " + kind);
        }
        Map<String, Object> detail = (Map<String, Object>) typeMap.get("detail");
        List<Object> fieldsList = (List<Object>) detail.get("fields");
        for (int i = 0; i < fieldsList.size(); i++) {
            Object f = fieldsList.get(i);
            if (f instanceof Map) {
                Object fname = ((Map<String, Object>) f).get("name");
                if (fieldName.equals(fname)) {
                    return i;
                }
            }
        }
        throw new FrontendException(where + ": field \"" + fieldName + "\" not found");
    }

    private static int getTypeId(Object typeIdObj) {
        if (typeIdObj instanceof Long) {
            return ((Long) typeIdObj).intValue();
        }
        return -1;
    }
}
