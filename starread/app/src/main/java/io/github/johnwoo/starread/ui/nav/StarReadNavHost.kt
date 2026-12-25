package io.github.johnwoo.starread.ui.nav

import androidx.compose.runtime.Composable
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import io.github.johnwoo.starread.ui.home.HomeScreen
import io.github.johnwoo.starread.ui.reader.ReaderScreen

object Routes {
    const val HOME = "home"
    const val READER = "reader/{bookId}"
    fun reader(bookId: Long) = "reader/$bookId"
}

@Composable
fun StarReadNavHost() {
    val navController = rememberNavController()
    NavHost(navController = navController, startDestination = Routes.HOME) {
        composable(Routes.HOME) {
            HomeScreen(onOpenBook = { id -> navController.navigate(Routes.reader(id)) })
        }
        composable(
            route = Routes.READER,
            arguments = listOf(navArgument("bookId") { type = NavType.LongType }),
        ) { entry ->
            ReaderScreen(onBack = { navController.popBackStack() })
        }
    }
}