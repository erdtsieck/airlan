package io.github.erdtsieck.airlan.ui

import android.app.Application
import io.github.erdtsieck.airlan.R
import io.github.erdtsieck.airlan.data.Alarm
import io.github.erdtsieck.airlan.data.Repository
import io.github.erdtsieck.airlan.data.TimerScheduler
import io.github.erdtsieck.airlan.data.UnitStore
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

private const val LIVING = "demo-living"
private const val BEDROOM = "demo-bedroom"

/** Two simulated units, both starting at 21 °C. */
@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelTest {
    private val dir = Files.createTempDirectory("airlan-vm").toFile()
    private val dispatcher = StandardTestDispatcher()

    @After
    fun cleanUp() {
        Dispatchers.resetMain()
        dir.deleteRecursively()
    }

    private fun units(test: suspend TestScope.(MainViewModel, Repository) -> Unit) = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val file = File(dir, "state.json")
        file.writeText(
            """{"deviceId": "airlan-1", "units": [
                {"airconId": "$LIVING", "name": "Living", "host": "", "demo": true},
                {"airconId": "$BEDROOM", "name": "Bedroom", "host": "", "demo": true}]}""",
        )
        val timers = object : TimerScheduler {
            override fun schedule(airconId: String, alarm: Alarm, atMillis: Long) = Unit
            override fun cancel(airconId: String, alarm: Alarm) = Unit
        }
        val repo = Repository(UnitStore(file), timers, { emptyList() })
        val vm = MainViewModel(Application(), repo)
        // A temperature shows once the unit has been read, which a switch does here.
        for (id in listOf(BEDROOM, LIVING)) {
            vm.select(id)
            runCurrent()
            vm.setPower(true)
            advanceUntilIdle()
        }
        test(vm, repo)
    }

    private fun TestScope.show(vm: MainViewModel, id: String) {
        vm.select(id)
        runCurrent()
    }

    private fun TestScope.tapWarmer(vm: MainViewModel) {
        vm.nudgeTemp(0.5)
        runCurrent()
    }

    @Test
    fun `a temperature goes to the unit it was tapped for, also after switching units`() = units { vm, repo ->
        tapWarmer(vm)
        show(vm, BEDROOM)
        assertNull("the other unit does not show it", vm.state.value.pendingTemp)
        advanceUntilIdle()

        assertEquals(21.5, repo.state(LIVING).presetTemp, 0.0)
        assertEquals(21.0, repo.state(BEDROOM).presetTemp, 0.0)
    }

    @Test
    fun `tapping on another unit does not drop the first one's temperature`() = units { vm, repo ->
        tapWarmer(vm)
        show(vm, BEDROOM)
        advanceTimeBy(300)
        tapWarmer(vm)
        tapWarmer(vm)
        advanceUntilIdle()

        assertEquals(21.5, repo.state(LIVING).presetTemp, 0.0)
        assertEquals(22.0, repo.state(BEDROOM).presetTemp, 0.0)
    }

    @Test
    fun `back on a unit, further taps count on from what it was about to get`() = units { vm, repo ->
        tapWarmer(vm)
        show(vm, BEDROOM)
        show(vm, LIVING)
        assertEquals(21.5, vm.state.value.pendingTemp)
        tapWarmer(vm)
        advanceUntilIdle()

        assertEquals(22.0, repo.state(LIVING).presetTemp, 0.0)
        assertNull(vm.state.value.pendingTemp)
    }

    @Test
    fun `a status names its unit only where another one is shown`() = units { vm, _ ->
        val shown = vm.state.value.copy(status = Status(R.string.error_unreachable, isError = true, airconId = LIVING))
        assertNull(shown.statusUnit)
        assertEquals("Living", shown.copy(selectedId = BEDROOM).statusUnit?.stored?.name)
        assertEquals("Living", shown.copy(screen = Screen.MANAGE).statusUnit?.stored?.name)
        assertNull("not about a unit", shown.copy(status = Status(R.string.searching)).statusUnit)
    }
}
