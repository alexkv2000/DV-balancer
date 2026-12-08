package kvo.itsnn.dvbalancer.http;

/**
 * Заголовки соглашения между балансером и DV.
 *
 * DV (начиная с IsAlive, затем и в остальных методах) может указывать в ответе
 * имя РЕАЛЬНОГО сервера, обработавшего запрос: x-dv-server: DOC-APP.
 * Заголовка может не быть — тогда балансер использует имя из конфигурации.
 * Клиентам балансер отдаёт то же имя в своём заголовке X-DV-Server.
 *
 * IP отправителя запроса балансер передаёт DV в X-Real-IP и X-Forwarded-For —
 * константы здесь, чтобы имя менялось в одном месте (если команда DV попросит другое).
 */
public final class DvHeaders {

    public static final String SERVER = "x-dv-server";

    /** IP отправителя запроса (клиента) — конвенция DV. */
    public static final String REAL_IP = "X-Real-IP";

    /** IP балансера, переславшего запрос (НЕ стандартная семантика XFF — конвенция DV). */
    public static final String FORWARDED_FOR = "X-Forwarded-For";

    private DvHeaders() { }
}