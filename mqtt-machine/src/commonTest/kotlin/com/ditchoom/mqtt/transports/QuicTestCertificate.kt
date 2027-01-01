package com.ditchoom.mqtt.transports

/** A self-signed P-256 certificate for `localhost` / `127.0.0.1` / `::1` (valid until 2126) and its PKCS#8 key: what the QUIC test server presents, and the one anchor the client trusts. Made for tests; it protects nothing. */
internal object QuicTestCertificate {
    val CERT_PEM: String =
        """
        -----BEGIN CERTIFICATE-----
        MIIBizCCATKgAwIBAgIUAsHGm2S5ywcDtU7LVazCE+b9zQcwCgYIKoZIzj0EAwIw
        FDESMBAGA1UEAwwJbG9jYWxob3N0MCAXDTI2MTIwNjEyMTAwMloYDzIxMjYxMTEy
        MTIxMDAyWjAUMRIwEAYDVQQDDAlsb2NhbGhvc3QwWTATBgcqhkjOPQIBBggqhkjO
        PQMBBwNCAAQZjnQmyyGI7S2e8IzPs20kPRYmXWAuuQtoN6uEy55VcUofzvuFqPo5
        KD018qsgEzSspIFEQFL+wGkuGZJBAAkHo2AwXjAdBgNVHQ4EFgQUN+DYPzdaxkSV
        yOzap9CEU11ti4QwDwYDVR0TAQH/BAUwAwEB/zAsBgNVHREEJTAjgglsb2NhbGhv
        c3SHBH8AAAGHEAAAAAAAAAAAAAAAAAAAAAEwCgYIKoZIzj0EAwIDRwAwRAIgfwn4
        7383uuUGSKMeX28nMQkih3Qeid8d+yh1i3XuxcYCIEHWYgmmfVEozJBXh5A/opsD
        qTYNMe9Avp9rY5vSehmp
        -----END CERTIFICATE-----
        """.trimIndent()

    val KEY_PEM: String =
        """
        -----BEGIN PRIVATE KEY-----
        MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgqAbAQSpAXBNX039Y
        EJYGyk/2hj9jxEaNPJW0fJTPiTehRANCAAQZjnQmyyGI7S2e8IzPs20kPRYmXWAu
        uQtoN6uEy55VcUofzvuFqPo5KD018qsgEzSspIFEQFL+wGkuGZJBAAkH
        -----END PRIVATE KEY-----
        """.trimIndent()
}
