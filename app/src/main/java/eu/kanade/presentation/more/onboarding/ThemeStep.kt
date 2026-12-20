package eu.kanade.presentation.more.onboarding

import android.app.Activity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import com.github.skydoves.colorpicker.compose.rememberColorPickerController
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.domain.ui.model.AppTheme
import eu.kanade.domain.ui.model.setAppCompatDelegateThemeMode
import eu.kanade.presentation.more.settings.widget.AppThemeModePreferenceWidget
import eu.kanade.presentation.more.settings.widget.AppThemePreferenceWidget
import eu.kanade.presentation.more.settings.widget.ThemeColorPickerWidget
import eu.kanade.tachiyomi.util.system.toast
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

internal class ThemeStep : OnboardingStep {

    override val isComplete: Boolean = true

    private val uiPreferences: UiPreferences = Injekt.get()

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val themeModePref = uiPreferences.themeMode()
        val themeMode by themeModePref.collectAsState()
        val appThemePref = uiPreferences.appTheme()
        val appTheme by appThemePref.collectAsState()
        val amoledPref = uiPreferences.themeDarkAmoled()
        val amoled by amoledPref.collectAsState()
        val customColorPref = uiPreferences.colorTheme()
        val customColor by customColorPref.collectAsState()
        val controller = rememberColorPickerController()

        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            AppThemeModePreferenceWidget(
                value = themeMode,
                onItemClick = {
                    themeModePref.set(it)
                    setAppCompatDelegateThemeMode(it)
                },
            )
            AppThemePreferenceWidget(
                value = appTheme,
                amoled = amoled,
                onItemClick = { appThemePref.set(it) },
            )
            if (appTheme == AppTheme.CUSTOM) {
                Spacer(modifier = Modifier.height(8.dp))
                ThemeColorPickerWidget(
                    controller = controller,
                    initialColor = Color(customColor),
                    onItemClick = { color, selectedTheme ->
                        customColorPref.set(color.toArgb())
                        appThemePref.set(selectedTheme)
                        context.toast("Custom theme color applied")
                        (context as? Activity)?.let { ActivityCompat.recreate(it) }
                    },
                )
            }
        }
    }
}
