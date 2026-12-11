package au.trainplanner.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import au.trainplanner.app.ui.PlannerScreen
import au.trainplanner.app.ui.PlannerViewModel
import au.trainplanner.app.ui.theme.TrainPlannerTheme

class MainActivity : ComponentActivity() {
    private val vm: PlannerViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            TrainPlannerTheme {
                PlannerScreen(vm)
            }
        }
    }
}
