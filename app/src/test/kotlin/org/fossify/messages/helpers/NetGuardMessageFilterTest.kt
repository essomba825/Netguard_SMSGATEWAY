package org.fossify.messages.helpers

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetGuardMessageFilterTest {
    @Test
    fun acceptsNetGuardClientMessageHeaders() {
        assertTrue(
            NetGuardMessageFilter.isNetGuardClientMessage(
                "[NETGUARD INGENIERIE]\nCode Client: NG-001\nDiagnostic terminé."
            )
        )
        assertTrue(
            NetGuardMessageFilter.isNetGuardClientMessage(
                "NetGuard Support\nCode Client : NG-002"
            )
        )
    }

    @Test
    fun acceptsNetGuardClientReferenceAndTicketFormats() {
        assertTrue(
            NetGuardMessageFilter.isNetGuardClientMessage(
                """
                    Bonjour,
                    Je signale une anomalie de connexion détectée par NetGuard.
                    Référence client : CLI-G5NXPW
                    Incident : Réseau Opérationnel (SYS_NOMINAL_10G)
                """.trimIndent()
            )
        )
        assertTrue(
            NetGuardMessageFilter.isNetGuardClientMessage(
                "[NetGuard] Signalement #TKT-27831 : Réseau Opérationnel. Merci de vérifier ma connexion."
            )
        )
    }

    @Test
    fun rejectsMessagesWithoutTheNetGuardTitleAndClientCode() {
        assertFalse(
            NetGuardMessageFilter.isNetGuardClientMessage(
                "Bonjour, votre rendez-vous est confirmé."
            )
        )
        assertFalse(
            NetGuardMessageFilter.isNetGuardClientMessage(
                "Message pour le service NETGUARD\nCode Client: NG-001"
            )
        )
        assertFalse(
            NetGuardMessageFilter.isNetGuardClientMessage(
                "[NETGUARD INGENIERIE]\nVotre connexion est rétablie."
            )
        )
        assertFalse(
            NetGuardMessageFilter.isNetGuardClientMessage(
                "Message pour le service NETGUARD\nCode Client: NG-001"
            )
        )
    }
}
