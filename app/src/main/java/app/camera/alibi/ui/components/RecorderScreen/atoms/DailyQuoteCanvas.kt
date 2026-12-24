package app.camera.alibi.ui.components.RecorderScreen.atoms

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

private data class DailyQuote(
    val text: String,
    val author: String,
)

/**
 * 会话级语录索引，保证首页与运行态之间切换时画面语录连贯不跳变。
 */
object QuoteSessionState {
    var currentIndex by mutableIntStateOf(
        (LocalDate.now().dayOfYear - 1).coerceAtLeast(0)
    )
}

private val ZH_QUOTES = listOf(
    DailyQuote("世间事，除了生死，哪一桩不是闲事。", "丰子恺"),
    DailyQuote("慢慢来，谁不是翻山越岭去爱。", "汪曾祺"),
    DailyQuote("你若爱，生活哪里都可爱。", "丰子恺"),
    DailyQuote("竹杖芒鞋轻胜马，谁怕？一蓑烟雨任平生。", "苏轼"),
    DailyQuote("且将新火试新茶，诗酒趁年华。", "苏轼"),
    DailyQuote("人生如逆旅，我亦是行人。", "苏轼"),
    DailyQuote("凡事发生，皆有利于我；心若安住，万物皆静。", "塞涅卡"),
    DailyQuote("不要因为走得太远，而忘记了当初为什么出发。", "纪伯伦"),
    DailyQuote("我们在世上遇到的每一种光，都是为了照亮自己的路。", "史铁生"),
    DailyQuote("且视他人之疑目如盏盏鬼火，大胆去走你的夜路。", "史铁生"),
    DailyQuote("我们终其一生，就是要摆脱他人的期待，找到真正的自己。", "伍绮诗"),
    DailyQuote("人这一生，最重要的是把自己的节奏找回来。", "汪曾祺"),
    DailyQuote("生活明朗，万物可爱，人间值得，未来可期。", "汪曾祺"),
    DailyQuote("岁月的风尘会吹落繁华，也会留下真正坚硬的东西。", "木心"),
    DailyQuote("从前的日色变得慢，车、马、邮件都慢。", "木心"),
    DailyQuote("保持内心的秩序，比急着改变外界更重要。", "马可·奥勒留"),
    DailyQuote("你的幸福取决于你的思想质量。", "马可·奥勒留"),
    DailyQuote("世界以痛吻我，要我报之以歌。", "泰戈尔"),
    DailyQuote("我们曾如此渴望命运的波澜，到最后才发现，人生最曼妙的风景，竟是内心的淡定与从容。", "杨绛"),
    DailyQuote("把每一天当作一本书来读，不急着翻到最后一页。", "随笔"),
)

private val EN_QUOTES = listOf(
    DailyQuote("The happiness of your life depends upon the quality of your thoughts.", "Marcus Aurelius"),
    DailyQuote("He who has a why to live can bear almost any how.", "Friedrich Nietzsche"),
    DailyQuote("Simplicity is the ultimate sophistication.", "Leonardo da Vinci"),
    DailyQuote("We suffer more often in imagination than in reality.", "Seneca"),
    DailyQuote("Stillness is where creativity and solutions to problems are found.", "Eckhart Tolle"),
    DailyQuote("Do not dwell in the past, do not dream of the future, concentrate the mind on the present moment.", "Buddha"),
    DailyQuote("Not all those who wander are lost.", "J. R. R. Tolkien"),
    DailyQuote("To live is the rarest thing in the world. Most people exist, that is all.", "Oscar Wilde"),
    DailyQuote("In the midst of winter, I found there was, within me, an invincible summer.", "Albert Camus"),
    DailyQuote("Quiet the mind, and the soul will speak.", "Ma Jaya Sati Bhagavati"),
    DailyQuote("Nature does not hurry, yet everything is accomplished.", "Lao Tzu"),
    DailyQuote("The best time to plant a tree was twenty years ago. The second best time is now.", "Proverb"),
    DailyQuote("Well begun is half done.", "Aristotle"),
    DailyQuote("Stay close to anything that makes you glad you are alive.", "Hafez"),
    DailyQuote("Let your plans be dark and impenetrable as night, and when you move, fall like a thunderbolt.", "Sun Tzu"),
    DailyQuote("Where there is ruin, there is hope for a treasure.", "Rumi"),
)

/**
 * 极简每日语录阅读画布：作为首页与运行态的统一视觉主体，轻触空白处可切换下一条语录。
 */
@Composable
fun DailyQuoteCanvas(
    modifier: Modifier = Modifier,
) {
    val isZh = remember { Locale.getDefault().language == "zh" }
    val quotes = remember(isZh) { if (isZh) ZH_QUOTES else EN_QUOTES }
    val currentQuote = quotes[QuoteSessionState.currentIndex % quotes.size]

    val dateLabel = remember(isZh) {
        val today = LocalDate.now()
        val pattern = if (isZh) "yyyy · MM · dd  EEE" else "yyyy · MM · dd  EEE"
        val locale = if (isZh) Locale.SIMPLIFIED_CHINESE else Locale.ENGLISH
        today.format(DateTimeFormatter.ofPattern(pattern, locale))
    }

    val interactionSource = remember { MutableInteractionSource() }

    Box(
        modifier = modifier
            .fillMaxSize()
            .clickable(
                interactionSource = interactionSource,
                indication = null,
            ) {
                QuoteSessionState.currentIndex = (QuoteSessionState.currentIndex + 1) % quotes.size
            }
            .verticalScroll(rememberScrollState())
            .padding(top = 64.dp, bottom = 96.dp, start = 32.dp, end = 32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 420.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = dateLabel,
                style = MaterialTheme.typography.labelMedium.copy(
                    letterSpacing = 1.8.sp,
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
            )

            Spacer(modifier = Modifier.height(36.dp))

            AnimatedContent(
                targetState = currentQuote,
                transitionSpec = {
                    fadeIn(animationSpec = tween(320)) togetherWith
                        fadeOut(animationSpec = tween(220))
                },
                label = "dailyQuoteTransition",
            ) { quote ->
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = "“",
                        fontFamily = FontFamily.Serif,
                        fontSize = 40.sp,
                        lineHeight = 40.sp,
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f),
                        modifier = Modifier
                            .align(Alignment.Start)
                            .padding(bottom = 8.dp),
                    )

                    Text(
                        text = quote.text,
                        fontFamily = FontFamily.Serif,
                        fontSize = 20.sp,
                        lineHeight = 34.sp,
                        letterSpacing = if (isZh) 1.sp else 0.2.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Spacer(modifier = Modifier.height(28.dp))

                    Box(
                        modifier = Modifier
                            .width(28.dp)
                            .height(1.dp)
                            .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)),
                    )

                    Spacer(modifier = Modifier.height(16.dp))

                    Text(
                        text = "—— ${quote.author}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}
