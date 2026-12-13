package com.gorden.dayexam.repository

import java.io.IOException

class AiNetworkException(message: String, cause: Throwable? = null) : IOException(message, cause)

class AiResponseParseException(message: String, cause: Throwable? = null) : Exception(message, cause)

class AiNoApiKeyException(message: String, cause: Throwable? = null) : Exception(message, cause)
