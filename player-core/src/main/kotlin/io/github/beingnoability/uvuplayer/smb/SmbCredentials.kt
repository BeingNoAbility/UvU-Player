package io.github.beingnoability.uvuplayer.smb

import io.github.beingnoability.uvuplayer.util.Crypto
import io.github.beingnoability.uvuplayer.domain.SmbConnection

/** 仅用于 MediaSourceCache 身份比较的凭据指纹，不返回明文。 */
fun smbCredentialsToken(connection: SmbConnection): String =
    Crypto.sha256Base64(
        connection.username + Char.MIN_VALUE + connection.domain + Char.MIN_VALUE + connection.password,
    )
