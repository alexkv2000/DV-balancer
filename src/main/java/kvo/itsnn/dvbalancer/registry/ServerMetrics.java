package kvo.itsnn.dvbalancer.registry;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

@Component
public class ServerMetrics {
    public ServerMetrics(ServerRegistry registry, MeterRegistry meters) {
        for (DvServer s : registry.all()) {
            Gauge.builder("dv.server.inflight", s, v -> v.getInFlight().get())
                    .tag("server", s.getName()).register(meters);
            Gauge.builder("dv.server.latency.ms", s, v -> v.getLatencyEma() / 1000.0)  // мкс -> мс
                    .tag("server", s.getName()).register(meters);
            Gauge.builder("dv.server.load", s, v -> v.getLoadX1000() / 1000.0)
                    .tag("server", s.getName()).register(meters);
            Gauge.builder("dv.server.healthy", s, v -> v.isHealthy() ? 1 : 0)
                    .tag("server", s.getName()).register(meters);
        }
    }
}