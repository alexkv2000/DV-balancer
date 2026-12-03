package kvo.itsnn.dvbalancer.registry;

import kvo.itsnn.dvbalancer.config.AppProperties;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

@Component
public class ServerRegistry {

    private final List<DvServer> servers;
    /** Серверы с разницей score меньше 5 мс (EMA в мкс) считаются одинаковыми. */
    private static final long TIE_THRESHOLD = 5_000L;
    private final AtomicInteger cursor = new AtomicInteger();

    public ServerRegistry(AppProperties props) {
        this.servers = props.getDv().getServers().stream()
                .map(s -> new DvServer(s.getName(), s.getBaseUrl(), props.getDv()))
                .toList();
        if (servers.isEmpty()) {
            throw new IllegalStateException("app.dv.servers пуст — задайте список серверов DocsVision");
        }
    }

    public List<DvServer> all() { return servers; }

    /**
     * Наименее загруженный из доступных, исключая уже опробованные.
     * «Почти одинаковые» (разница < TIE_THRESHOLD) раздаются по кругу — при равных
     * латентностях это даёт равномерное распределение вместо монополии.
     * Загруженный (in-flight ≈ +1 с), оштрафованный таймаутом (+60 с) и нездоровый
     * в «одинаковые» не попадают — их по-прежнему обходит argmin.
     */
    public DvServer leastLoadedExcluding(Set<String> exclude) {
        List<DvServer> candidates = servers.stream()
                .filter(s -> !exclude.contains(s.getName()))
                .filter(DvServer::isAvailable)
                .toList();
        if (candidates.isEmpty()) return null;
        long best = candidates.stream().mapToLong(DvServer::score).min().orElseThrow();
        List<DvServer> top = candidates.stream()
                .filter(s -> s.score() - best <= TIE_THRESHOLD)
                .toList();
        return top.size() == 1
                ? top.get(0)
                : top.get(Math.floorMod(cursor.getAndIncrement(), top.size()));
    }
}