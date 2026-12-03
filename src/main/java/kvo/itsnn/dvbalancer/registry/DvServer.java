package kvo.itsnn.dvbalancer.registry;

import kvo.itsnn.dvbalancer.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class DvServer {

    private static final Logger log = LoggerFactory.getLogger(DvServer.class);

    private final String name;
    private final URI baseUri;
    private final AppProperties.Dv conf;

    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicLong latencyEma = new AtomicLong(100_000); // мкс (старт 100 мс)
    private final AtomicLong loadX1000 = new AtomicLong(0);        // нагрузка DV endpoint, 0..1000
    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private volatile boolean healthy = true;
    private volatile String realName;   // как DV назвал себя в x-dv-server (null = ещё не называл)

    public DvServer(String name, String baseUri, AppProperties.Dv conf) {
        this.name = name;
        this.baseUri = URI.create(baseUri);
        this.conf = conf;
    }

    public String getName() { return name; }
    public URI getBaseUri() { return baseUri; }
    public boolean isHealthy() { return healthy; }
    public long getLatencyEma() { return latencyEma.get(); }        // мкс
    public long getLoadX1000() { return loadX1000.get(); }
    public String getRealName() { return realName; }
    AtomicInteger getInFlight() { return inFlight; }                // для метрик

    /** Готов принять запрос: живой и не превышен лимит одновременных. */
    public boolean isAvailable() {
        return healthy && inFlight.get() < conf.getMaxConcurrentPerServer();
    }

    /**
     * Чем меньше score, тем менее загружен сервер. Все слагаемые — в микросекундах:
     * in-flight = 1 с за каждый запрос, EMA-латентность, нагрузка DV (если включена).
     */
    public long score() {
        long loadPart = conf.getLoad().getWeight() > 0
                ? loadX1000.get() * conf.getLoad().getWeight() / 1000 : 0;
        return inFlight.get() * 1_000_000L + latencyEma.get() + loadPart;
    }

    public void begin() { inFlight.incrementAndGet(); }
    public void end()   { inFlight.decrementAndGet(); }

    /** @param micros свежая латентность, мкс (пробы и бизнес-запросы). */
    public void updateLatency(long micros) {
        latencyEma.updateAndGet(v -> (long) (v + 0.2 * (micros - v)));
    }

    /** normalized = value/max-value из load endpoint, ожидается 0..1 (клэмпим от сюрпризов). */
    public void updateLoad(double normalized) {
        long v = Math.round(Math.clamp(normalized, 0.0, 1.0) * 1000);
        loadX1000.set(v);
    }

    /**
     * Успех (проба): сбрасывает счётчик сбоев; возврат в ротацию логируется здесь же.
     */
    public void markSuccess() {
        consecutiveFailures.set(0);
        if (!healthy) {
            healthy = true;
            log.info("DV '{}': вернулся в ротацию", name);
        }
    }

    /**
     * +1 к последовательным сбоям. При достижении healthFailThreshold сервер выводится
     * из ротации; лог WARN с причиной пишется ЗДЕСЬ — вызывающий не сможет «забыть».
     *
     * @param reason причина сбоя: HTTP-код, транспортная ошибка, перекрёстная 404-проверка
     * @return true, если сервер только что стал «недоступен»
     */
    public boolean markFailure(String reason) {
        int failures = consecutiveFailures.incrementAndGet();
        if (failures >= conf.getHealthFailThreshold() && healthy) {
            healthy = false;
            log.warn("DV '{}': выведен из ротации — {} (сбоев подряд: {})", name, reason, failures);
            return true;
        }
        return false;
    }

    /**
     * DV назвал себя в заголовке x-dv-server (если заголовка нет — метод не вызывается).
     * Первое имя — INFO, смена — WARN, несовпадение с конфигурацией (регистр не важен) — WARN.
     * Имя НИГДЕ не влияет на маршрутизацию: только диагностика и честный X-DV-Server клиенту.
     */
    public void setRealName(String reported) {
        if (reported == null || reported.isBlank()) return;
        String v = reported.trim();
        if (v.equalsIgnoreCase(realName)) return;                 // ничего нового
        String prev = realName;
        realName = v;
        if (prev == null) {
            log.info("DV '{}': сервер представился как '{}'", name, v);
        } else {
            log.warn("DV '{}': имя изменилось '{}' -> '{}'", name, prev, v);
        }
        if (!v.equalsIgnoreCase(name)) {
            log.warn("DV '{}': отвечает как '{}' — проверьте base-url/DNS "
                    + "(за именем может скрываться другой сервер)", name, v);
        }
    }

    public URI resolve(String path) {
        String base = baseUri.toString();
        if (!base.endsWith("/") && !path.startsWith("/")) base = base + "/";
        return URI.create(base + path);
    }
}