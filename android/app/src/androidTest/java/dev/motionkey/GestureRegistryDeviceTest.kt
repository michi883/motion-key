package dev.motionkey

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.motionkey.actions.CreatorAction
import dev.motionkey.capture.DemoLibrary
import dev.motionkey.gestures.GestureRegistry
import dev.motionkey.training.DatasetFingerprint
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The gesture registry and the dataset it points at, on a real device.
 *
 * `GestureRegistryTest` covers the same class on the JVM and is not enough. The
 * registry parses its own tiny JSON with a regex, and **Android's regex engine is
 * ICU while the JVM's is `java.util.regex`**: the pattern `\{[^}]*}` compiles on
 * the JVM and throws `PatternSyntaxException` on every phone, because ICU refuses
 * a bare `}`. The tolerant `runCatching` around loading turned that into "every
 * gesture you created is gone when you reopen the app", with no error anywhere.
 *
 * So the round trip has to be proved where the app actually runs. Anything that
 * parses or formats on-device belongs in here, not only in a unit test.
 */
@RunWith(AndroidJUnit4::class)
class GestureRegistryDeviceTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var file: File

    @Before
    fun setUp() {
        file = File(context.cacheDir, "device_gestures_${System.nanoTime()}.json")
        file.delete()
    }

    @Test
    fun slotsSurviveARestartOnDevice() {
        val registry = GestureRegistry(file)
        // Arbitrary names: MotionKey has no gesture vocabulary of its own.
        registry.add("Quokka flick", CreatorAction.TAKE_PHOTO).getOrThrow()
        registry.add("Lasso spin!", CreatorAction.TELEPROMPTER_NEXT).getOrThrow()

        // A fresh instance is exactly what a cold launch does.
        val reloaded = GestureRegistry(file)

        assertNull("loading reported an error: ${reloaded.loadError}", reloaded.loadError)
        assertEquals(2, reloaded.slots().size)
        assertEquals("Quokka flick", reloaded.slots()[0].displayName)
        assertEquals("quokka_flick", reloaded.slots()[0].name)
        assertEquals(CreatorAction.TAKE_PHOTO, reloaded.slots()[0].action)
        assertEquals("lasso_spin", reloaded.slots()[1].name)
        assertEquals(CreatorAction.TELEPROMPTER_NEXT, reloaded.slots()[1].action)
    }

    @Test
    fun thePhotoCountdownSurvivesTheRoundTripOnDevice() {
        // A new key in the hand-written JSON, read back by the same ICU regex
        // that once wiped every slot on restart. Whether the user's photo waits
        // three seconds is not something to discover was lost on a reboot.
        val registry = GestureRegistry(file)
        registry.add("Counted in", CreatorAction.TAKE_PHOTO).getOrThrow()
        registry.add("Instant", CreatorAction.TAKE_PHOTO, photoCountdown = false).getOrThrow()

        val reloaded = GestureRegistry(file)
        assertNull("loading reported an error: ${reloaded.loadError}", reloaded.loadError)
        assertEquals(true, reloaded.slots()[0].photoCountdown)
        assertEquals(false, reloaded.slots()[1].photoCountdown)
    }

    @Test
    fun quotesAndPunctuationSurviveTheRoundTripOnDevice() {
        val registry = GestureRegistry(file)
        registry.add("""Wave "hello" — twice""", CreatorAction.TAKE_PHOTO).getOrThrow()

        val reloaded = GestureRegistry(file)
        assertNull(reloaded.loadError)
        assertEquals("""Wave "hello" — twice""", reloaded.slots().single().displayName)
        assertEquals("wave_hello_twice", reloaded.slots().single().name)
    }

    @Test
    fun renamingKeepsTheRecordingsWhereTheyAreOnDevice() {
        // The stored name is frozen at creation, so a rename moves nothing on
        // disk and cannot change the class the model was trained under. Checked
        // on device because the registry's parser is ICU here, not java.util.regex.
        val root = File(context.cacheDir, "device_demos_${System.nanoTime()}")
        root.deleteRecursively()
        val library = DemoLibrary(root)
        val registry = GestureRegistry(file)
        registry.add("First name", CreatorAction.TOGGLE_RECORDING).getOrThrow()
        repeat(2) {
            library.newClip("first_name").apply {
                parentFile?.mkdirs()
                writeText("clip\n")
            }
        }

        registry.update("first_name", "Second name", CreatorAction.TOGGLE_RECORDING).getOrThrow()

        assertEquals(2, library.count("first_name"))
        val reloaded = GestureRegistry(file).slots().single()
        assertEquals("first_name", reloaded.name)
        assertEquals("Second name", reloaded.displayName)
        root.deleteRecursively()
    }

    @Test
    fun theFingerprintChangesWhenTheDatasetDoesOnDevice() {
        val root = File(context.cacheDir, "device_fp_${System.nanoTime()}")
        root.deleteRecursively()
        val library = DemoLibrary(root)
        val registry = GestureRegistry(file)
        registry.add("Quokka flick", CreatorAction.TELEPROMPTER_NEXT).getOrThrow()

        fun fingerprint() = DatasetFingerprint.of(registry.slots()) { className ->
            library.clips(className).map { it.name }
        }

        val empty = fingerprint()
        library.newClip("quokka_flick").apply {
            parentFile?.mkdirs()
            writeText("clip\n")
        }
        val withClip = fingerprint()
        assertNotEquals("adding a recording did not change the fingerprint", empty, withClip)

        // Re-pointing the gesture must NOT invalidate the model: the classifier
        // maps a motion to a class index and has never seen an action id. This
        // is the check that the fix holds on the device's own hashing, not just
        // on the JVM.
        registry.update("quokka_flick", "Quokka flick", CreatorAction.TAKE_PHOTO).getOrThrow()
        assertEquals("re-pointing an action invalidated the model", withClip, fingerprint())

        // Renaming must not either.
        registry.update("quokka_flick", "Renamed entirely", CreatorAction.TAKE_PHOTO).getOrThrow()
        assertEquals("renaming invalidated the model", withClip, fingerprint())

        root.deleteRecursively()
    }
}
