package mxat.mixin;

import java.util.function.Supplier;

import mxat.app.Target;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Baseline candidate. The handler allocates an anonymous inner class, which is what makes Mixin register a synthetic
 * inner class for the target ({@code Target$Anonymous$...}) - the thing the synthetic-class gate judges. The captured
 * variable set ({@code cir} only) is the candidate's field table.
 */
@Mixin(Target.class)
public class TargetMixin {

	@Inject(method = "run", at = @At("RETURN"))
	private void onReturn(CallbackInfoReturnable<String> cir) {
		Supplier<String> tag = new Supplier<String>() {
			@Override
			public String get() {
				return "anon-a" + (cir == null ? "?" : "!");
			}
		};
		Target.TRACE.append("handler@RETURN[" + tag.get() + "];");
	}
}
