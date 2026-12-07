package com.drawingbuddy.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.drawingbuddy.core.data.DrawingSessionMode
import com.drawingbuddy.core.navigation.AppRoute
import com.drawingbuddy.feature.eye.EyeScreen
import com.drawingbuddy.feature.solo.SoloScreen
import com.drawingbuddy.feature.viewer.ViewerScreen
import com.drawingbuddy.ui.home.HomeScreen

@Composable
fun DrawingBuddyNavHost(
    modifier: Modifier = Modifier,
    navController: NavHostController = rememberNavController(),
) {
    NavHost(
        navController = navController,
        startDestination = AppRoute.HOME,
        modifier = modifier,
    ) {
        composable(AppRoute.HOME) {
            HomeScreen(
                onEyeClick = { navController.navigate(AppRoute.EYE) },
                onViewerClick = { navController.navigate(AppRoute.viewer()) },
                onSoloClick = { navController.navigate(AppRoute.solo()) },
                onOpenSession = { session ->
                    val route = when (session.mode) {
                        DrawingSessionMode.VIEWER -> AppRoute.viewer(session.id)
                        DrawingSessionMode.SOLO -> AppRoute.solo(session.id)
                    }
                    navController.navigate(route)
                },
            )
        }
        composable(AppRoute.EYE) {
            EyeScreen(
                onNavigateBack = { navController.popBackStack() },
            )
        }
        composable(
            route = AppRoute.VIEWER_PATTERN,
            arguments = listOf(
                navArgument(AppRoute.ARG_SESSION_ID) {
                    type = NavType.LongType
                    defaultValue = -1L
                },
            ),
        ) {
            ViewerScreen(
                onNavigateBack = { navController.popBackStack() },
            )
        }
        composable(
            route = AppRoute.SOLO_PATTERN,
            arguments = listOf(
                navArgument(AppRoute.ARG_SESSION_ID) {
                    type = NavType.LongType
                    defaultValue = -1L
                },
            ),
        ) {
            SoloScreen(
                onNavigateBack = { navController.popBackStack() },
            )
        }
    }
}
