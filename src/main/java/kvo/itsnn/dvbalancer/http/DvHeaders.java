package kvo.itsnn.dvbalancer.http;

/**
 * Заголовки соглашения между балансером и DV.
 *
 * DV (начиная с IsAlive, затем и в остальных методах) может указывать в ответе
 * имя РЕАЛЬНОГО сервера, обработавшего запрос: x-dv-server: DOC-APP.
 * Заголовка может не быть — тогда балансер использует имя из конфигурации.
 * Клиентам балансер отдаёт то же имя в своём заголовке X-DV-Server.
 */
public final class DvHeaders {

    public static final String SERVER = "x-dv-server";

    private DvHeaders() { }
}