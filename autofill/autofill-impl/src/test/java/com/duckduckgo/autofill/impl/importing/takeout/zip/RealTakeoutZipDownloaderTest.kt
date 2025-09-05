package com.duckduckgo.autofill.impl.importing.takeout.zip

import android.webkit.CookieManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.duckduckgo.common.test.CoroutineTestRule
import dagger.Lazy
import java.io.IOException
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.MockedStatic
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

@RunWith(AndroidJUnit4::class)
class RealTakeoutZipDownloaderTest {

    @get:Rule
    val coroutineTestRule: CoroutineTestRule = CoroutineTestRule()

    private val mockOkHttpClient = mock<OkHttpClient>()
    private val mockCall = mock<Call>()
    private val mockResponse = mock<Response>()
    private val mockCookieManager = mock<CookieManager>()
    private val lazyOkHttpClient = Lazy { mockOkHttpClient }
    private lateinit var mockedCookieManager: MockedStatic<CookieManager>

    private val testee = RealTakeoutZipDownloader(
        okHttpClient = lazyOkHttpClient,
        dispatchers = coroutineTestRule.testDispatcherProvider,
    )

    companion object {
        private const val TEST_URL = "https://takeout.google.com/download/test.zip"
        private const val TEST_USER_AGENT = "TestAgent/1.0"
    }

    @Before
    fun setup() {
        mockedCookieManager = Mockito.mockStatic(CookieManager::class.java)
        mockedCookieManager.`when`<CookieManager> { CookieManager.getInstance() }.thenReturn(mockCookieManager)
        whenever(mockOkHttpClient.newCall(any())).thenReturn(mockCall)
        whenever(mockCall.execute()).thenReturn(mockResponse)
    }

    @After
    fun tearDown() {
        mockedCookieManager.close()
    }

    @Test
    fun whenDownloadSucceedsThenReturnsZipData() = runTest {
        val expectedResponseBody = "zip file content"
        configureRequestWithCookies()
        configureSuccessfulResponse(expectedResponseBody)

        val result = testee.downloadZip(TEST_URL, TEST_USER_AGENT).toResponseBody().string()
        assertEquals(expectedResponseBody, result)
    }

    @Test(expected = IOException::class)
    fun whenDownloadFailsWithHttpErrorThenThrowsIOException() = runTest {
        whenever(mockResponse.isSuccessful).thenReturn(false)
        whenever(mockResponse.code).thenReturn(404)
        whenever(mockResponse.message).thenReturn("Not Found")
        testee.downloadZip(TEST_URL, TEST_USER_AGENT)
    }

    @Test(expected = IOException::class)
    fun whenResponseBodyIsNullThenThrowsIOException() = runTest {
        whenever(mockResponse.isSuccessful).thenReturn(true)
        whenever(mockResponse.body).thenReturn(null)
        testee.downloadZip(TEST_URL, TEST_USER_AGENT)
    }

    @Test
    fun whenNoCookiesAvailableThenStillMakesRequest() = runTest {
        val expectedResponseBody = "zip file content"
        configureRequestWithNoCookies()
        configureSuccessfulResponse(expectedResponseBody)

        val result = testee.downloadZip(TEST_URL, TEST_USER_AGENT).toResponseBody().string()
        assertEquals(expectedResponseBody, result)
    }

    @Test(expected = IOException::class)
    fun whenExceptionThrownDuringExecuteThenPropagatesException() = runTest {
        val expectedException = IOException("Network error")
        whenever(mockCall.execute()).thenThrow(expectedException)
        testee.downloadZip(TEST_URL, TEST_USER_AGENT)
    }

    @Suppress("SameParameterValue")
    private fun configureSuccessfulResponse(responseBody: String) {
        val expectedZipData = responseBody.toByteArray()
        whenever(mockResponse.body).thenReturn(expectedZipData.toResponseBody("application/zip".toMediaType()))
        whenever(mockResponse.isSuccessful).thenReturn(true)
    }

    private fun configureRequestWithCookies() {
        whenever(mockCookieManager.getCookie(TEST_URL)).thenReturn("session=abc123")
    }

    private fun configureRequestWithNoCookies() {
        whenever(mockCookieManager.getCookie(TEST_URL)).thenReturn(null)
    }
}
