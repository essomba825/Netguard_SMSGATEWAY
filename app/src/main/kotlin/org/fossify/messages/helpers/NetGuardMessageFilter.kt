package org.fossify.messages.helpers

object NetGuardMessageFilter {
    fun isNetGuardClientMessage(body: String): Boolean {
        val lines = body.trimStart()
            .lineSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .toList()

        val hasNetGuardHeader = lines.firstOrNull()?.let(NETGUARD_HEADER_PATTERN::containsMatchIn) == true
        val hasClientCode = lines.drop(1).take(3).any(CLIENT_CODE_PATTERN::containsMatchIn)
        val hasReferenceClient = REFERENCE_CLIENT_PATTERN.containsMatchIn(body)
        val mentionsNetGuard = NETGUARD_MENTION_PATTERN.containsMatchIn(body)
        val hasTicketReference = TICKET_REFERENCE_PATTERN.containsMatchIn(body)

        return (hasNetGuardHeader && (hasClientCode || hasTicketReference)) ||
            (mentionsNetGuard && hasReferenceClient)
    }

    private val NETGUARD_HEADER_PATTERN = Regex("^\\[?NETGUARD(?:\\b|\\])", RegexOption.IGNORE_CASE)
    private val NETGUARD_MENTION_PATTERN = Regex("\\bNETGUARD\\b", RegexOption.IGNORE_CASE)
    private val CLIENT_CODE_PATTERN = Regex("^CODE\\s*CLIENT\\s*:", RegexOption.IGNORE_CASE)
    private val REFERENCE_CLIENT_PATTERN = Regex(
        "^\\s*(?:RÉFÉRENCE|REFERENCE)\\s+CLIENT\\s*:\\s*\\S+",
        setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
    )
    private val TICKET_REFERENCE_PATTERN = Regex(
        "\\bSIGNALEMENT\\s*#\\s*TKT-[A-Z0-9-]+\\b",
        RegexOption.IGNORE_CASE
    )
}
