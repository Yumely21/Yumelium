package zone.rong.mixinbooter;

import java.util.List;

/**
 * COMPILE-ONLY STUB — never packaged (it lives in the {@code stubs} source set, see build.gradle).
 *
 * <p>Mirrors the part of MixinBooter's {@code ILateMixinLoader} that this mod implements
 * ({@code com.yumelium.yumelium.YumeliumLateMixins}). The REAL interface ships inside every Cleanroom loader
 * (0.5.x through 0.7.x, where MixinBooter is built in) and is what the class links against at runtime. It has to be
 * stubbed for compilation because Cleanroom 0.7.14+ marks the whole {@code zone.rong.mixinbooter} package
 * {@code @HideFromUserdev}, and CleanroomGradle 0.23+ strips hidden classes from the compile classpath.</p>
 *
 * <p>Upstream deprecates this interface (MixinBooter 11+) in favour of listing the config in the
 * {@code MixinConfigs} manifest attribute. That replacement is only safe on Cleanroom 0.7+, where mods are
 * discovered before mixin configs are prepared; on older loaders an early config that names another mod's class
 * poisons Foundation's negative class cache. Keep the late loader for as long as pre-0.7 loaders are supported.</p>
 */
public interface ILateMixinLoader {
    List<String> getMixinConfigs();

    default boolean shouldMixinConfigQueue(String mixinConfig) {
        return true;
    }

    default void onMixinConfigQueued(String mixinConfig) {
    }
}
