package mxat.mixin;

import java.util.function.Supplier;

import mxat.app.Target;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Refused candidate: the anonymous class now captures one more local, so the synthetic class' field table changes.
 * That is exactly the shape the gate refuses (a structural change to a class that is already loaded), and it is a
 * candidate that really is different from the baseline - not the same bytes retried.
 */
@Mixin(Target.class)
public class TargetMixin {

	@Inject(method = "run", at = @At("RETURN"))
	private void onReturn(CallbackInfoReturnable<String> cir) {
		String extra = "x";
		Supplier<String> tag = new Supplier<String>() {
			@Override
			public String get() {
				return "anon-x" + extra + (cir == null ? "?" : "!");
			}
		};
		Target.TRACE.append("handler@RETURN[" + tag.get() + "];");
	}
}
