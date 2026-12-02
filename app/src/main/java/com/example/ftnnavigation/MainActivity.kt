package com.example.ftnnavigation

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.example.ftnnavigation.ui.FtnApp
import com.example.ftnnavigation.ui.theme.FTNNavigationTheme

class MainActivity : ComponentActivity() {
    /** Mesto do koga treba prikazati rutu (dodir na obaveštenje "kreni"); null kad je obrađeno. */
    private var routeRequest by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Posle okreta/obnove procesa intent je isti - ruta je već bila prikazana.
        if (savedInstanceState == null) routeRequest = routeTarget(intent)
        // Fiksno, ne po sistemskoj temi: gore je tirkizna traka (bele ikonice), dole svetla površina.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        setContent {
            FTNNavigationTheme {
                FtnApp(routeRequest = routeRequest, onRouteRequestHandled = { routeRequest = null })
            }
        }
    }

    /** Aplikacija je već otvorena (FLAG_ACTIVITY_SINGLE_TOP iz obaveštenja). */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        routeTarget(intent)?.let { routeRequest = it }
    }

    /** Pokretanje iz nedavnih aplikacija ponavlja stari intent obaveštenja - tada ne. */
    private fun routeTarget(intent: Intent?): String? =
        intent?.takeIf { it.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0 }?.getStringExtra(EXTRA_ROUTE_TO)

    companion object {
        const val EXTRA_ROUTE_TO = "route_to"

        // Svaki PendingIntent koji otvara aplikaciju ima svoj requestCode. Android PendingIntent-e poredi bez flagova i extras-a, pa su
        // obaveštenje o polasku, obaveštenje praćenja, budilnik i widget sa istim (0) bili JEDAN PendingIntent: FLAG_UPDATE_CURRENT
        // menja samo extras, flagovi ostaju od prvog. Teren 53 (02.12.2026, n-track): dodir na probno obaveštenje za vreme praćenja
        // je nosio flagove obaveštenja praćenja (NEW_TASK | CLEAR_TOP, bez SINGLE_TOP) - aktivnost napravljena ponovo, praćenje izgubljeno.
        const val REQUEST_DEPARTURE = 1
        const val REQUEST_TRACKING = 2
        const val REQUEST_ALARM_CLOCK = 3
        const val REQUEST_WIDGET = 4

        /** Otvara aplikaciju; već otvorena dobija [onNewIntent] i ne pravi se ponovo (praćenje i stanje Mape ostaju). */
        fun openIntent(context: Context): Intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
}
