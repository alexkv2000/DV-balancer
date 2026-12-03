package kvo.itsnn.dvbalancer.poll;

import kvo.itsnn.dvbalancer.config.AppProperties;
import kvo.itsnn.dvbalancer.core.Dispatcher;
import kvo.itsnn.dvbalancer.core.DispatchException;
import kvo.itsnn.dvbalancer.http.DvHttpClient;
import kvo.itsnn.dvbalancer.http.DvResponse;
import kvo.itsnn.dvbalancer.store.ResultWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * Один документ из таблицы. Правила queue: failover + 15с->30с->45с + ретрай по 45с
 * бесконечно — документ из таблицы «просто ждёт», пока не появится свободный сервер DV.
 */
@Component
public class RowProcessor {

    private static final Logger log = LoggerFactory.getLogger(RowProcessor.class);

    private final Dispatcher dispatcher;
    private final DvHttpClient http;
    private final ResultWriter resultWriter;
    private final AppProperties.Forward forward;
    private final AppProperties.DispatchRules queueRules;

    public RowProcessor(Dispatcher dispatcher, DvHttpClient http,
                        ResultWriter resultWriter, AppProperties props) {
        this.dispatcher = dispatcher;
        this.http = http;
        this.resultWriter = resultWriter;
        this.forward = props.getForward();
        this.queueRules = props.getDispatch().getQueue();
    }

    public void process(DocRow row) {
        try {
            byte[] payload = PayloadBuilder.build(row);
            Map<String, String> headers = new HashMap<>();
            headers.put("Content-Type", forward.getContentType());
            if (!forward.getAuthHeaderName().isBlank()) {
                headers.put(forward.getAuthHeaderName(), forward.getAuthHeaderValue());
            }

            DvResponse resp = dispatcher.dispatch(server ->
                    http.send(server, forward.getMethod(), forward.getEndpointPath(),
                            headers, new ByteArrayInputStream(payload)), queueRules);
            log.info("Документ {} -> DV '{}' (HTTP {})", row.idSed(), resp.server(), resp.status());
            try (resp) {
                resultWriter.writeResult(row, resp);      // тело DV стримится в BLOB
            }

        } catch (DispatchException e) {
            log.error("Документ {}: не доставлен — {}", row.idSed(), e.getMessage());
            resultWriter.writeError(row, "DISPATCH", e.getMessage());
        } catch (Exception e) {
            log.error("Документ {}: ошибка", row.idSed(), e);
            resultWriter.writeError(row, "UNEXPECTED", e.toString());
        }
    }
}