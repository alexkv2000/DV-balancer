package kvo.itsnn.dvbalancer.poll;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;

public final class PayloadBuilder {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private PayloadBuilder() { }

    /** JSON из строки таблицы. ⚠️ Подставьте реальный контракт API DocsVision. */
    public static byte[] build(DocRow r) {
        ObjectNode n = MAPPER.createObjectNode();
        put(n, "idSed", r.idSed());
        put(n, "idSedAgr", r.idSedAgr());
        if (r.idContrCons() != null) n.put("idContrCons", r.idContrCons());
        put(n, "regNumber", r.regNumber());
        if (r.regDate() != null) n.put("regDate", r.regDate().toString());
        put(n, "codeDds", r.codeDds());
        put(n, "codeFb", r.codeFb());
        put(n, "signAcc", r.signAcc());
        put(n, "flagVerify", r.flagVerify());
        put(n, "molLogin", r.molLogin());
        if (r.molDateEnter() != null) n.put("molDateEnter", r.molDateEnter().toString());
        put(n, "comentTovar", r.comentTovar());
        put(n, "codeDept", r.codeDept());
        return n.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void put(ObjectNode n, String field, String v) {
        if (v != null) n.put(field, v);
    }
}