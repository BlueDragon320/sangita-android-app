package com.sangita.app.data.remote.api

import com.sangita.app.data.local.preferences.UserPreferences
import okhttp3.Interceptor
import okhttp3.Response

class AuthInterceptor(private val userPreferences: UserPreferences) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val requestToken = userPreferences.getToken()

        val requestBuilder = original.newBuilder()
            .header("User-Agent", "Sangita-Android-Native/1.0.0")
            .header("X-Client-App", "android")

        if (!requestToken.isNullOrBlank()) {
            requestBuilder.header("Authorization", "Bearer $requestToken")
        }

        val request = requestBuilder.build()
        val response = chain.proceed(request)

        if (response.code == 401 && !original.url.encodedPath.endsWith("/api/login")) {
            val currentToken = userPreferences.getToken()
            if (!requestToken.isNullOrBlank() && currentToken == requestToken) {
                userPreferences.clearAuth()
            }
        }

        return response
    }
}
