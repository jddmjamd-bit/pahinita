package com.torneosflash.servicio;

import com.google.gson.JsonObject;
import com.torneosflash.config.AppConfig;
import com.torneosflash.dao.GenericDAO;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VozDiscordServiceTest {
    @Test
    void generaNombresDeCanalNeutrosParaSalaPrivadaOPartida() {
        assertEquals("sala-890abc", VozDiscordService.nombreCanal("sala_1730123456890_abc", 0));
        assertEquals("sala-42", VozDiscordService.nombreCanal("sala_42", 99));
        assertEquals("partida-77", VozDiscordService.nombreCanal("", 77));
        assertEquals("partida-77", VozDiscordService.nombreCanal(null, 77));
    }

    // ---------- Presencia del rival en la llamada ----------

    private static final String CANAL = "555000111222333444";
    private static final String DISCORD_RIVAL = "999000111222333444";

    private static AppConfig configConDiscord() {
        return new AppConfig(Map.of(
                "DISCORD_CLIENT_ID", "111222333444555666",
                "DISCORD_CLIENT_SECRET", "secreto-de-prueba",
                "DISCORD_BOT_TOKEN", "token-de-prueba",
                "DISCORD_GUILD_ID", "777888999000111222"));
    }

    /** Discord de mentira: cuenta las consultas y responde lo que se le configure. */
    private static final class DiscordFalso extends DiscordApiCliente {
        int consultas = 0;
        boolean rivalConectado = false;
        boolean falla = false;
        String ultimaCuenta = "";

        DiscordFalso(AppConfig config) {
            super(config);
        }

        @Override
        public boolean estaEnCanalDeVoz(String discordId, String canalId) throws DiscordException {
            consultas++;
            ultimaCuenta = discordId;
            if (falla) throw new DiscordException(500, "Discord caído");
            return rivalConectado && CANAL.equals(canalId);
        }
    }

    /** BD de mentira: el usuario 1 está en la sala privada con el usuario 2, que tiene (o no) Discord vinculado. */
    private static GenericDAO bdSalaConRival(boolean conSala, boolean rivalVinculado) {
        return new GenericDAO(null) {
            @Override
            public JsonObject queryOne(String sql, Object... params) {
                if (sql.contains("FROM active_matches am")) {
                    if (!conSala) return null;
                    JsonObject sala = new JsonObject();
                    sala.addProperty("sala_id", "sala_1730123456890_abc");
                    sala.addProperty("user1_id", 1);
                    sala.addProperty("user2_id", 2);
                    sala.addProperty("iniciado", false);
                    sala.addProperty("match_db_id", 0);
                    return sala;
                }
                if (sql.contains("FROM voice_channels WHERE sala_id = ?")) {
                    JsonObject canal = new JsonObject();
                    canal.addProperty("id", 5);
                    canal.addProperty("discord_channel_id", CANAL);
                    canal.addProperty("estado", "activo");
                    return canal;
                }
                if (sql.contains("FROM discord_links WHERE user_id = ?")) {
                    if (!rivalVinculado || (int) params[0] != 2) return null;
                    JsonObject vinculo = new JsonObject();
                    vinculo.addProperty("discord_id", DISCORD_RIVAL);
                    return vinculo;
                }
                if (sql.contains("SELECT username FROM users")) {
                    JsonObject usuario = new JsonObject();
                    usuario.addProperty("username", "rival_cr");
                    return usuario;
                }
                return null;
            }
        };
    }

    @Test
    void avisaCuandoElRivalYaEstaConectadoAlCanalDeLaSala() {
        AppConfig config = configConDiscord();
        DiscordFalso discord = new DiscordFalso(config);
        discord.rivalConectado = true;
        VozDiscordService voz = new VozDiscordService(bdSalaConRival(true, true), discord, config);

        JsonObject r = voz.presencia(1);

        assertTrue(r.get("rivalEnLlamada").getAsBoolean());
        assertEquals("rival_cr", r.get("rivalUsername").getAsString());
        assertEquals(DISCORD_RIVAL, discord.ultimaCuenta, "Se consulta la cuenta de Discord del RIVAL, no la de quien pregunta.");
        assertFalse(r.toString().contains(DISCORD_RIVAL), "La respuesta nunca expone el id de Discord del rival.");
    }

    @Test
    void noAvisaSiElRivalNoEstaEnLaLlamada() {
        AppConfig config = configConDiscord();
        DiscordFalso discord = new DiscordFalso(config);
        VozDiscordService voz = new VozDiscordService(bdSalaConRival(true, true), discord, config);

        JsonObject r = voz.presencia(1);

        assertFalse(r.get("rivalEnLlamada").getAsBoolean());
        assertFalse(r.has("rivalUsername"));
    }

    @Test
    void sinSalaOSinDiscordDelRivalNoConsultaADiscord() {
        AppConfig config = configConDiscord();
        DiscordFalso discord = new DiscordFalso(config);
        discord.rivalConectado = true;

        assertFalse(new VozDiscordService(bdSalaConRival(false, true), discord, config)
                .presencia(1).get("rivalEnLlamada").getAsBoolean());
        assertFalse(new VozDiscordService(bdSalaConRival(true, false), discord, config)
                .presencia(1).get("rivalEnLlamada").getAsBoolean());
        assertEquals(0, discord.consultas);
    }

    @Test
    void reutilizaLaRespuestaDeDiscordEntreConsultasSeguidasDeLosDosJugadores() {
        AppConfig config = configConDiscord();
        DiscordFalso discord = new DiscordFalso(config);
        discord.rivalConectado = true;
        VozDiscordService voz = new VozDiscordService(bdSalaConRival(true, true), discord, config);

        voz.presencia(1);
        voz.presencia(1);
        voz.presencia(1);

        assertEquals(1, discord.consultas, "Varias consultas seguidas deben costar una sola llamada a Discord.");
    }

    @Test
    void siDiscordFallaResponderFalsoSinLanzar() {
        AppConfig config = configConDiscord();
        DiscordFalso discord = new DiscordFalso(config);
        discord.falla = true;
        VozDiscordService voz = new VozDiscordService(bdSalaConRival(true, true), discord, config);

        assertFalse(voz.presencia(1).get("rivalEnLlamada").getAsBoolean());
    }

    @Test
    void exigeSesion() {
        AppConfig config = configConDiscord();
        VozDiscordService voz = new VozDiscordService(bdSalaConRival(true, true), new DiscordFalso(config), config);

        org.junit.jupiter.api.Assertions.assertThrows(ServicioException.class, () -> voz.presencia(0));
    }
}
