package com.crystaltides.core.metrics;

import com.crystaltides.core.metrics.ServerMetricsSnapshot.WorldStats;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PrometheusFormatterTest {

    private static final ServerMetricsSnapshot SNAPSHOT = new ServerMetricsSnapshot(
            19.97, 12.5, 7, 100,
            List.of(new WorldStats("world", 1234, 567), new WorldStats("world_nether", 80, 12)),
            2_147_483_648L, 8_589_934_592L, 10_000L);

    @Test
    @DisplayName("Expone cada gauge con HELP, TYPE y su valor")
    void testFormatsGauges() {
        String text = PrometheusFormatter.format(SNAPSHOT, 10_000L);

        assertTrue(text.contains("# HELP crystaltides_tps "));
        assertTrue(text.contains("# TYPE crystaltides_tps gauge\ncrystaltides_tps 19.97\n"));
        assertTrue(text.contains("crystaltides_mspt_milliseconds 12.5\n"));
        assertTrue(text.contains("crystaltides_players_online 7\n"));
        assertTrue(text.contains("crystaltides_players_max 100\n"));
        assertTrue(text.contains("crystaltides_jvm_heap_used_bytes 2147483648\n"));
        assertTrue(text.contains("crystaltides_jvm_heap_max_bytes 8589934592\n"));
        assertTrue(text.endsWith("\n"), "el formato de texto exige salto de línea final");
    }

    @Test
    @DisplayName("Las métricas por mundo llevan la etiqueta world y un solo bloque HELP/TYPE")
    void testFormatsPerWorldSeries() {
        String text = PrometheusFormatter.format(SNAPSHOT, 10_000L);

        assertTrue(text.contains("crystaltides_world_loaded_chunks{world=\"world\"} 1234\n"));
        assertTrue(text.contains("crystaltides_world_loaded_chunks{world=\"world_nether\"} 80\n"));
        assertTrue(text.contains("crystaltides_world_entities{world=\"world\"} 567\n"));
        assertEquals(1, text.split("# TYPE crystaltides_world_entities gauge", -1).length - 1);
    }

    @Test
    @DisplayName("La antigüedad del snapshot crece si el hilo principal deja de refrescarlo")
    void testSnapshotAge() {
        assertTrue(PrometheusFormatter.format(SNAPSHOT, 10_000L).contains("crystaltides_snapshot_age_seconds 0.0\n"));
        assertTrue(PrometheusFormatter.format(SNAPSHOT, 42_500L).contains("crystaltides_snapshot_age_seconds 32.5\n"));
    }

    @Test
    @DisplayName("Escapa barra invertida, comillas y saltos de línea en las etiquetas")
    void testEscapesLabels() {
        assertEquals("a\\\\b\\\"c\\nd", PrometheusFormatter.escapeLabel("a\\b\"c\nd"));
        assertEquals("mundo_normal", PrometheusFormatter.escapeLabel("mundo_normal"));
    }
}
