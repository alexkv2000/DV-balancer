package kvo.itsnn.dvbalancer.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

@Getter
@Setter
@ConfigurationProperties(prefix = "app")
public class AppProperties {

    private final Dv dv = new Dv();
    private final Dispatch dispatch = new Dispatch();
    private final Forward forward = new Forward();

    @Getter @Setter
    public static class Dv {
        private List<Server> servers = new ArrayList<>();
        private Duration connectTimeout = Duration.ofSeconds(3);
        private Duration responseTimeout = Duration.ofSeconds(60);
        private String probePath;
        private Duration probeInterval = Duration.ofSeconds(5);
        private Duration probeTimeout = Duration.ofSeconds(2);
        private int healthFailThreshold = 3;
        private int maxConcurrentPerServer = 50;
        private final Load load = new Load();
        private final Tls tls = new Tls();

        /** TLS к DV. trust-store не задан — доверяем стандартному трастстору JVM. */
        @Getter @Setter
        public static class Tls {
            private String trustStore;              // classpath:… или file:…
            private String trustStorePassword;
            private String trustStoreType = "PKCS12";
        }

        @Getter @Setter
        public static class Server {
            private String name;
            private String baseUrl;
        }

        /** Endpoint нагрузки DV. enabled=false -> score = probe-латентность + in-flight. */
        @Getter @Setter
        public static class Load {
            private boolean enabled;
            private String path;
            private String field = "load";     // числовое поле в JSON-ответе
            private double maxValue = 100;     // нормировка: value / max-value -> 0..1
            private long weight = 10000;       // вес (0..1)*weight в score сервера
        }
    }

    /** Два набора правил: документы из таблицы (могут ждать) и REST (получают ошибку). */
    @Getter @Setter
    public static class Dispatch {
        private final DispatchRules queue = new DispatchRules();
        private final DispatchRules rest = new DispatchRules();
    }

    @Getter @Setter
    public static class DispatchRules {
        private int serversPerCycle = 3;                            // серверов до паузы/ошибки
        private List<Duration> waitEscalation = new ArrayList<>();  // [] = без ожидания
        private boolean repeatLastWaitForever = false;              // последний интервал — бесконечно
        private Duration deadline = Duration.ZERO;                  // общий лимит попыток (0 = нет)
    }

    @Getter @Setter
    public static class Forward {
        private String endpointPath;
        private String method;
        private String contentType;
        private String authHeaderName;
        private String authHeaderValue = "";
    }

}