package kvo.itsnn.dvbalancer.registry;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.function.ToDoubleFunction;

@Component
public class ServerMetrics {

    private static final String TAG_SERVER = "server";

    public ServerMetrics(ServerRegistry registry, MeterRegistry meters) {
        for (DvServer s : registry.all()) {
            gauge(meters, "dv.server.inflight", s, v -> v.getInFlight().get());
            gauge(meters, "dv.server.latency.ms", s, v -> v.getLatencyEma() / 1000.0);  // мкс -> мс
            gauge(meters, "dv.server.load", s, v -> v.getLoadX1000() / 1000.0);
            gauge(meters, "dv.server.healthy", s, v -> v.isHealthy() ? 1 : 0);
        }
    }

    private void gauge(MeterRegistry meters, String name, DvServer s,
                       ToDoubleFunction<DvServer> fn) {
        Gauge.builder(name, s, fn)
                .tag(TAG_SERVER, s.getName())
                .register(meters);
    }
}