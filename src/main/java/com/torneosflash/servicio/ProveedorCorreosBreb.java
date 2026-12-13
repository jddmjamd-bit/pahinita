package com.torneosflash.servicio;

import java.io.IOException;
import java.time.Instant;
import java.util.List;

/** Abstracción inyectable para consultar correos bancarios reales o simulados en pruebas JUnit. */
public interface ProveedorCorreosBreb {
    boolean isDisponible();
    List<ImapBrebCliente.CorreoTransferenciaBreb> leerTransferenciasRecientes(Instant desde) throws IOException;

    /** Marca como revisados en el proveedor los correos ya persistidos en PostgreSQL. */
    default void confirmarPersistidos(List<ImapBrebCliente.CorreoTransferenciaBreb> persistidos) {}
}
