package com.lightningkite.lightningserver.sessions

import com.lightningkite.lightningserver.sessions.proofs.PinBasedProofEndpoints
import com.lightningkite.lightningserver.typed.apiclient.ApiClientLogin
import com.lightningkite.lightningserver.typed.apiclient.ApiClientProof

/**
 * Returns an [ApiClientLogin] that logs in to these sessions by proving [proofs], taken in order until a role's
 * required strength is reached.
 */
public fun AuthEndpoints<*, *>.apiClientLogin(proofs: List<PinBasedProofEndpoints>): ApiClientLogin = ApiClientLogin(
    login = login,
    token = tokenSimple,
    proofs = proofs.map { ApiClientProof(it.name, it.property, it.strength, it.start, it.prove) },
)
