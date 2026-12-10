package kvo.itsnn.dvbalancer.api;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import kvo.itsnn.dvbalancer.config.AppProperties;
import kvo.itsnn.dvbalancer.core.Dispatcher;
import kvo.itsnn.dvbalancer.http.DvResponse;
import kvo.itsnn.dvbalancer.registry.ServerRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ProxyControllerTest {

    private static final String SERVER = "echo";
    private static final String LOCATION = "Location";
    private static final String CONTENT_TYPE = "Content-Type";
    private static final String X_DV_SERVER = "X-DV-Server";
    private static final String JSON = "application/json";

    @Test
    void relativeLocationIsPrefixedWithProxy() throws Exception {
        MockHttpServletResponse resp = proxy(new DvResponse(SERVER, 302,
                Map.of(LOCATION, List.of("/CDvService/x/GetApiInfo/")),
                body("")));

        assertEquals(302, resp.getStatus());
        assertEquals("/proxy/CDvService/x/GetApiInfo/", resp.getHeader(LOCATION));
        assertEquals(SERVER, resp.getHeader(X_DV_SERVER));
    }

    @Test
    void locationWithLeadingSpaceIsTrimmed() throws Exception {
        MockHttpServletResponse resp = proxy(new DvResponse(SERVER, 302,
                Map.of(LOCATION, List.of("  /CDvService/x/")),
                body("")));

        assertEquals("/proxy/CDvService/x/", resp.getHeader(LOCATION));
    }

    @Test
    void absoluteLocationIsUntouched() throws Exception {
        String absolute = "http://doc-dev:4842/CDvService/x/";
        MockHttpServletResponse resp = proxy(new DvResponse(SERVER, 302,
                Map.of(LOCATION, List.of(absolute)),
                body("")));

        assertEquals(absolute, resp.getHeader(LOCATION));
    }

    @Test
    void noLocationIsFine() throws Exception {
        MockHttpServletResponse resp = proxy(new DvResponse(SERVER, 200,
                Map.of(CONTENT_TYPE, List.of(JSON)),
                body("{\"ok\":true}")));

        assertEquals(200, resp.getStatus());
        assertNull(resp.getHeader(LOCATION));
        assertEquals(JSON, resp.getHeader(CONTENT_TYPE));
    }

    /** InputStream из строки — вместо повторов new ByteArrayInputStream(...). */
    private static InputStream body(String s) {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Прогоняет GET через реальный ProxyController, подставив «заглушечный»
     * Dispatcher, который возвращает заранее приготовленный ответ DV.
     * DvHttpClient в этом сценарии не вызывается — передаём null.
     */
    private MockHttpServletResponse proxy(DvResponse dvResp) throws Exception {
        AppProperties props = new AppProperties();
        AppProperties.Dv.Server s = new AppProperties.Dv.Server();
        s.setName(SERVER);
        s.setBaseUrl("http://localhost:9999");
        props.getDv().getServers().add(s);

        Dispatcher dispatcher = new Dispatcher(new ServerRegistry(props), new SimpleMeterRegistry()) {
            @Override
            @SuppressWarnings("unchecked")
            public <T> T dispatch(DvOperation<T> op, AppProperties.DispatchRules rules) {
                return (T) dvResp;   // DV «ответил» готовым ответом
            }
        };

        ProxyController controller = new ProxyController(dispatcher, null, props);

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/proxy/CDvService/x/GetApiInfo");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        controller.proxy(req, resp);
        return resp;
    }
}