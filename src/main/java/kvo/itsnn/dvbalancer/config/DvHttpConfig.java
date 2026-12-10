package kvo.itsnn.dvbalancer.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ResourceLoader;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.security.GeneralSecurityException;
import java.security.KeyStore;

/**
 * HTTP-политика соединений к DV в одном месте: TLS, версия, connect-timeout.
 * Пробы (HealthMonitor) и бизнес-запросы (DvHttpClient) используют ОДИН HttpClient.
 */
@Configuration
public class DvHttpConfig {

    /**
     * Трастстор для проверки сертификатов DV. Без app.dv.tls.trust-store —
     * стандартный трастстор JVM. Битый путь/пароль валит старт приложения,
     * а не первую пробу.
     */
    @Bean
    public SSLContext dvSslContext(AppProperties props, ResourceLoader loader)
            throws GeneralSecurityException, IOException {
        AppProperties.Dv.Tls tls = props.getDv().getTls();
        if (tls.getTrustStore() == null || tls.getTrustStore().isBlank()) {
            return SSLContext.getDefault();
        }
        char[] pwd = tls.getTrustStorePassword() == null
                ? new char[0] : tls.getTrustStorePassword().toCharArray();
        TrustManagerFactory tmf =
                TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        try (InputStream in = loader.getResource(tls.getTrustStore()).getInputStream()) {
            KeyStore ts = KeyStore.getInstance(tls.getTrustStoreType());
            ts.load(in, pwd);
            tmf.init(ts);
        }
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    /**
     * HTTP/1.1 закреплён: с переходом на https дефолт (h2 через ALPN) дал бы
     * пробам и бизнесу разные протоколы. Подтвердит DV поддержку HTTP/2 —
     * менять здесь, в одном месте.
     */
    @Bean(destroyMethod = "")
    public HttpClient dvSSLHttpClient(AppProperties props, SSLContext dvSslContext) {
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(props.getDv().getConnectTimeout())
                .followRedirects(HttpClient.Redirect.NORMAL)
                .sslContext(dvSslContext)
                .build();
    }
}