package com.juneapps.freezer

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

@OptIn(ExperimentalCoroutinesApi::class)
class FreezerViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val application = mock(Application::class.java)
    private val pm = mock(PackageManager::class.java)
    private val icon = mock(Drawable::class.java)
    private val store = FakeRecords()
    private val operations = FakeOperations()
    private lateinit var model: FreezerViewModel

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        `when`(application.packageManager).thenReturn(pm)
    }
    @After fun tearDown() { Dispatchers.resetMain() }

    private fun createModel() {
        model = FreezerViewModel(application, operations, store, dispatcher) {}
    }
    private fun app(id: String) = InstalledApp("test.$id", id, icon, false)
    private fun allowRestore(item: InstalledApp) {
        val info = mock(ApplicationInfo::class.java)
        `when`(pm.getApplicationInfo(item.packageName, PackageManager.MATCH_DISABLED_COMPONENTS)).thenReturn(info)
        `when`(pm.getApplicationIcon(info)).thenReturn(icon)
    }

    @Test fun failedBulkSelectionCanBeRetriedWithoutRepeatingSuccessfulApps() = runTest(dispatcher) {
        val first = app("first")
        val second = app("second")
        operations.freezeResults[second.packageName] = ArrayDeque(listOf(FreezeRepository.FreezeResult.PermissionDenied, FreezeRepository.FreezeResult.Success))
        createModel(); runCurrent()
        model.selectApps(listOf(first, second)); runCurrent()
        assertEquals(setOf(second.packageName), model.failedAppIds.value)
        assertEquals(listOf(first.packageName), store.records.map { it.packageName })
        model.selectApps(listOf(second)); runCurrent()
        assertTrue(model.failedAppIds.value.isEmpty())
        assertEquals(setOf(first.packageName, second.packageName), store.records.map { it.packageName }.toSet())
        assertEquals(listOf(first.packageName, second.packageName, second.packageName), operations.freezeCalls)
    }

    @Test fun fallbackRequiresConsentAndRecordsTheChosenMethod() = runTest(dispatcher) {
        val item = app("fallback")
        operations.freezeResults[item.packageName] = ArrayDeque(listOf(FreezeRepository.FreezeResult.Error("unsupported"), FreezeRepository.FreezeResult.Error("unsupported")))
        createModel(); runCurrent()
        model.selectApps(listOf(item)); runCurrent()
        assertEquals(item, model.fallbackApp.value)
        model.resolveFallback(false); runCurrent()
        assertTrue(operations.disableCalls.isEmpty())
        assertTrue(store.records.isEmpty())
        model.selectApps(listOf(item)); runCurrent()
        model.resolveFallback(true); runCurrent()
        assertEquals(listOf(item.packageName), operations.disableCalls)
        assertEquals("disabled", store.records.single().method)
        assertTrue(model.failedAppIds.value.isEmpty())
    }

    @Test fun failedUnfreezeKeepsRecordAndSuccessfulRetryRemovesIt() = runTest(dispatcher) {
        val item = app("frozen")
        store.records.add(FrozenAppRecord(item.packageName, item.appName, 1, "suspended"))
        allowRestore(item)
        operations.unfreezeResults.addAll(listOf(FreezeRepository.FreezeResult.ShizukuNotRunning, FreezeRepository.FreezeResult.Success))
        createModel(); runCurrent()
        assertEquals(listOf(item.packageName), model.selectedApps.value.map { it.packageName })
        model.removeApp(item); runCurrent()
        assertEquals(1, store.records.size)
        assertEquals(1, model.selectedApps.value.size)
        model.removeApp(item); runCurrent()
        assertTrue(store.records.isEmpty())
        assertEquals(listOf(item.packageName to "suspended", item.packageName to "suspended"), operations.unfreezeCalls)
        model.completeShatter(item.packageName)
        assertTrue(model.selectedApps.value.isEmpty())
    }

    @Test fun reconciliationKeepsUnknownStateAndRemovesConfirmedUnfrozenRecord() = runTest(dispatcher) {
        val item = app("restore")
        store.records.add(FrozenAppRecord(item.packageName, item.appName, 1, "suspended"))
        allowRestore(item)
        operations.suspended = null
        createModel(); runCurrent()
        model.checkShizukuStatus(); runCurrent()
        assertEquals(1, store.records.size)
        assertEquals(1, model.selectedApps.value.size)
        operations.suspended = false
        model.checkShizukuStatus(); runCurrent()
        assertTrue(store.records.isEmpty())
        assertTrue(model.selectedApps.value.isEmpty())
    }

    private class FakeRecords : FrozenRecords {
        val records = mutableListOf<FrozenAppRecord>()
        override fun loadFrozenApps() = records.toList()
        override fun addFrozenApp(record: FrozenAppRecord) { records.removeAll { it.packageName == record.packageName }; records.add(record) }
        override fun removeFrozenApp(packageName: String) { records.removeAll { it.packageName == packageName } }
        override fun isOnboardingComplete() = true
        override fun markOnboardingComplete() = Unit
    }
    private class FakeOperations : FreezeOperations {
        val freezeResults = mutableMapOf<String, ArrayDeque<FreezeRepository.FreezeResult>>()
        val unfreezeResults = ArrayDeque<FreezeRepository.FreezeResult>()
        val freezeCalls = mutableListOf<String>()
        val disableCalls = mutableListOf<String>()
        val unfreezeCalls = mutableListOf<Pair<String, String>>()
        var suspended: Boolean? = true
        override fun isShizukuReady() = true
        override fun hasPermission() = true
        override fun freezeApp(packageName: String): FreezeRepository.FreezeResult {
            freezeCalls.add(packageName)
            return freezeResults[packageName]?.removeFirstOrNull() ?: FreezeRepository.FreezeResult.Success
        }
        override fun disableApp(packageName: String): FreezeRepository.FreezeResult { disableCalls.add(packageName); return FreezeRepository.FreezeResult.Success }
        override fun unfreezeApp(packageName: String, method: String): FreezeRepository.FreezeResult {
            unfreezeCalls.add(packageName to method)
            return unfreezeResults.removeFirstOrNull() ?: FreezeRepository.FreezeResult.Success
        }
        override fun isSuspended(packageName: String): Boolean = suspended ?: throw IllegalStateException("state unavailable")
    }
}

