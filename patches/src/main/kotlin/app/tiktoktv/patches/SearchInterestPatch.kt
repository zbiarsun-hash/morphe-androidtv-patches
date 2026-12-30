package app.tiktoktv.patches

import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.patch.bytecodePatch
import app.tiktoktv.patches.shared.Constants.COMPATIBILITY_TIKTOK_TV

private const val INTEREST = "Lapp/template/extension/extension/Interest;"

@Suppress("unused")
val searchInterestPatch = bytecodePatch(
    name = "Search interest feed",
    description = "Mixes posts from your searches into the For You feed.",
    default = false,
) {
    compatibleWith(COMPATIBILITY_TIKTOK_TV)
    extendWith("extensions/extension.mpe")

    execute {
        fun hook(owner: String, parameter: String, call: String) {
            var hooked = 0
            mutableClassDefBy(owner).methods.forEach { method ->
                val index = method.parameterTypes.indexOfFirst { it.toString() == parameter }
                val body = method.implementation
                if (index < 0 || body == null) return@forEach
                // Every parameter here is an object or int, so each takes one register.
                val wide = method.parameterTypes.count { it.toString() == "J" || it.toString() == "D" }
                val register = body.registerCount - method.parameterTypes.size - wide + index +
                    method.parameterTypes.take(index).count { it.toString() == "J" || it.toString() == "D" }
                method.addInstruction(
                    0,
                    "invoke-static/range {v$register .. v$register}, $INTEREST->$call(Ljava/lang/Object;)V",
                )
                hooked++
            }
            check(hooked > 0) { "No method to hook in $owner" }
        }

        mutableClassDefBy("Lcom/bytedance/retrofit2/CallServerInterceptor;").methods
            .single { m ->
                m.name == "intercept" &&
                    m.parameterTypes.map { it.toString() } == listOf("Lcom/bytedance/retrofit2/d/a\$a;")
            }
            .apply {
                addInstruction(
                    0,
                    "invoke-interface {p1}, Lcom/bytedance/retrofit2/d/a\$a;->a()Lcom/bytedance/retrofit2/b/c;",
                )
                addInstruction(1, "move-result-object v0")
                addInstruction(2, "invoke-static {v0}, $INTEREST->remember(Ljava/lang/Object;)V")
            }

        hook(
            "Lcom/ss/android/ugc/aweme/tv/search/v2/b/d/d;",
            "Lcom/ss/android/ugc/aweme/tv/search/v2/b/c/a/b/f;",
            "learn",
        )
        hook(
            "Lcom/ss/android/ugc/aweme/tv/feed/fragment/g;",
            "Lcom/ss/android/ugc/aweme/feed/model/FeedItemList;",
            "mix",
        )
    }
}
