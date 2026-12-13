package com.torneosflash.servicio;

import com.torneosflash.config.AppConfig;
import com.torneosflash.servicio.DistribucionCorreoService.SnapshotDistribucion;
import com.torneosflash.servicio.ImapBrebCliente.CorreoTransferenciaBreb;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RecargaBrebYDistribucionTest {

    @Test
    void parsearCorreoNequiBrebRealSinSignoPesosYVerificadoDkimSpf() {
        String subjectB64 = Base64.getEncoder().encodeToString("¡Recibiste plata por Bre-B!".getBytes(StandardCharsets.UTF_8));
        String raw = "From: Nequi <notificaciones@nequi.com.co>\r\n"
                + "Subject: =?UTF-8?B?" + subjectB64 + "?=\r\n"
                + "Date: Wed, 09 Dec 2026 18:15:30 +0000\r\n"
                + "Message-ID: <breb-test-001@nequi.com.co>\r\n"
                + "Authentication-Results: mx.google.com; dkim=pass header.i=@nequi.com.co; spf=pass smtp.mailfrom=nequi.com.co\r\n"
                + "Content-Type: text/plain; charset=UTF-8\r\n"
                + "\r\n"
                + "Hola Juan, ¡Recibiste 15000 de MARIA FERNANDA GOMEZ el 09 de diciembre de 2026 a las 13:15, desde el banco Bancolombia.\r\n";

        CorreoTransferenciaBreb parsed = ImapBrebCliente.parsearYAnalizarCorreo(
                101L,
                raw.getBytes(StandardCharsets.ISO_8859_1),
                List.of("notificaciones@nequi.com.co"),
                true);

        assertNotNull(parsed);
        assertEquals(101L, parsed.uid());
        assertEquals("breb-test-001@nequi.com.co", parsed.messageId());
        assertEquals("notificaciones@nequi.com.co", parsed.remitente());
        assertEquals("MARIA FERNANDA GOMEZ", parsed.pagadorNombre());
        assertEquals("Bancolombia", parsed.bancoOrigen());
        assertEquals("bre-b", parsed.canalPago());
        assertEquals(0, new BigDecimal("15000").compareTo(parsed.monto()));
        assertEquals(Instant.parse("2026-12-09T18:15:30Z"), parsed.fechaCorreo());
    }

    @Test
    void rechazaCorreosDeSalidaRemitenteNoPermitidoYFalloDkimSpf() {
        String cuerpoIngreso = "From: Nequi <notificaciones@nequi.com.co>\r\n"
                + "Subject: Recibiste plata\r\n"
                + "Date: Wed, 09 Dec 2026 18:15:30 +0000\r\n"
                + "Authentication-Results: mx.google.com; dkim=fail; spf=softfail\r\n"
                + "Content-Type: text/plain; charset=UTF-8\r\n\r\n"
                + "Recibiste 20000 de CARLOS PEREZ el 09 de diciembre de 2026.\r\n";
        assertNull(ImapBrebCliente.parsearYAnalizarCorreo(
                1L, cuerpoIngreso.getBytes(StandardCharsets.ISO_8859_1),
                List.of("notificaciones@nequi.com.co"), true));

        String remitenteFalso = "From: Impostor <notificaciones@falso.com>\r\n"
                + "Subject: Recibiste plata\r\n"
                + "Date: Wed, 09 Dec 2026 18:15:30 +0000\r\n"
                + "Authentication-Results: mx.google.com; dkim=pass; spf=pass\r\n"
                + "Content-Type: text/plain; charset=UTF-8\r\n\r\n"
                + "Recibiste 20000 de CARLOS PEREZ.\r\n";
        assertNull(ImapBrebCliente.parsearYAnalizarCorreo(
                2L, remitenteFalso.getBytes(StandardCharsets.ISO_8859_1),
                List.of("notificaciones@nequi.com.co"), true));

        String salida = "From: Nequi <notificaciones@nequi.com.co>\r\n"
                + "Subject: Enviaste plata\r\n"
                + "Date: Tue, 09 Dec 2026 18:15:30 +0000\r\n"
                + "Authentication-Results: mx.google.com; dkim=pass; spf=pass\r\n"
                + "Content-Type: text/plain; charset=UTF-8\r\n\r\n"
                + "Enviaste $20.000 a CARLOS PEREZ desde tu Nequi.\r\n";
        assertNull(ImapBrebCliente.parsearYAnalizarCorreo(
                3L, salida.getBytes(StandardCharsets.ISO_8859_1),
                List.of("notificaciones@nequi.com.co"), true));

        String bancolombiaHtml = "From: Bancolombia <alertasynotificaciones@notificacionesbancolombia.com>\r\n"
                + "Subject: Transferencia recibida\r\n"
                + "Date: Wed, 09 Dec 2026 19:00:00 +0000\r\n"
                + "Authentication-Results: mx.google.com; dkim=pass; spf=pass\r\n"
                + "Content-Type: text/html; charset=UTF-8\r\n\r\n"
                + "<p>Bancolombia le informa que recibiste una transferencia por $25.000,00 de Andrea López a tu cuenta.</p>\r\n";
        CorreoTransferenciaBreb parsedBanco = ImapBrebCliente.parsearYAnalizarCorreo(
                4L, bancolombiaHtml.getBytes(StandardCharsets.ISO_8859_1),
                List.of("alertasynotificaciones@notificacionesbancolombia.com"), true);
        assertNotNull(parsedBanco);
        assertEquals(0, new BigDecimal("25000").compareTo(parsedBanco.monto()));
        assertEquals("", parsedBanco.pagadorNombre());
        assertEquals("", parsedBanco.bancoOrigen());
        assertEquals("transferencia_bancaria", parsedBanco.canalPago());
    }

    @Test
    void coincidenciaDeNombreOApellidoIgnoraTildesMayusculasYConectores() {
        assertTrue(RecargaBrebAutoService.coincideNombrePagador("juan", "JUAN DAVID PEREZ"));
        assertTrue(RecargaBrebAutoService.coincideNombrePagador("Pérez", "JUAN DAVID PEREZ"));
        assertTrue(RecargaBrebAutoService.coincideNombrePagador("maria gomez", "MARIA DEL CARMEN RODRIGUEZ"));
        assertFalse(RecargaBrebAutoService.coincideNombrePagador("de del la", "MARIA DEL PILAR"));
        assertFalse(RecargaBrebAutoService.coincideNombrePagador("andres", "JUAN DAVID PEREZ"));
        assertFalse(RecargaBrebAutoService.coincideNombrePagador("j", "JOSE LUIS"));
    }

    @Test
    void simulacionBrebNoSePuedeInvocarDesdeZonaNormal() {
        RecargaBrebAutoService servicio = new RecargaBrebAutoService(null, null, null, null, null, null);
        ServicioException error = assertThrows(ServicioException.class,
                () -> servicio.simularCorreoBrebEnZonaPruebas(1));
        assertEquals(403, error.getStatus());
    }

    @Test
    void formatoCorreoDistribucionIncluyeSoloApartadosVigentes() {
        AppConfig cfg = new AppConfig(Map.of(
                "DATABASE_URL", "postgres://u:p@localhost:5432/db",
                "JWT_SECRET", "clave-de-prueba-super-larga-1234567890",
                "APP_BASE_URL", "https://example.invalid"
        ));
        DistribucionCorreoService srv = new DistribucionCorreoService(null, null, cfg, null, null);
        SnapshotDistribucion snap = new SnapshotDistribucion(
                new BigDecimal("120000"),
                new BigDecimal("135000"),
                new BigDecimal("45000"),
                new BigDecimal("30000"),
                new BigDecimal("50000"),
                new BigDecimal("12000"),
                new BigDecimal("38000"),
                new BigDecimal("233000")
        );
        String cuerpo = srv.formatearCorreoNuevaDistribucion("Partida #42 finalizada", snap);
        assertTrue(cuerpo.contains("Saldo jugadores (Admin)"));
        assertTrue(cuerpo.contains("Bolsillo Sorteos (actual)"));
        assertTrue(cuerpo.contains("Bolsillo Rankings / Leaderboard (actual)"));
        assertTrue(cuerpo.contains("Ganancia Admin disponible (actual)"));
        assertTrue(cuerpo.contains("Partida #42 finalizada"));
    }
}
