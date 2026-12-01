package mxat.mixin;

import java.util.function.Supplier;

import mxat.app.Target;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Recovery candidate: the captured variable set is back to the baseline's ({@code cir} only, so the synthetic field
 * table matches), only the body text changes. That is what the product's own recovery instruction asks for - "change
 * the capture list ... to start a new candidate" - and it must be accepted in the same session.
 */
@Mixin(Target.class)
public class TargetMixin {

	@Inject(method = "run", at = @At("RETURN"))
	private void onReturn(CallbackInfoReturnable<String> cir) {
		Supplier<String> tag = new Supplier<String>() {
			@Override
			public String get() {
				return "anon-c" + (cir == null ? "?" : "!");
			}
		};
		Target.TRACE.append("handler@RETURN[" + tag.get() + "];");
	}
}
