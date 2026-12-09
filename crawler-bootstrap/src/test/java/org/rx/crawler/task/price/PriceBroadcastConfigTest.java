package org.rx.crawler.task.price;

import org.junit.jupiter.api.Test;
import org.rx.crawler.config.AppConfig;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 随包发布的 application.yml 要把降价事件广播给 fanli。
 * 键名写错时绑定不报错，只会悄悄回到默认值（关闭、没有订阅者），所以直接拿这份 yml 绑定一遍。
 */
class PriceBroadcastConfigTest {
    @Test
    void shippedConfigBroadcastsPriceDropsToXiaofan() throws Exception {
        AppConfig.PriceWatchConfig config = shippedPriceWatchConfig();

        assertTrue(config.isEnabled());
        //邮件通道保持关闭，只走 webhook
        assertFalse(config.isNotifyEnabled());

        AppConfig.PriceBroadcastConfig broadcast = config.getBroadcast();
        assertTrue(broadcast.isEnabled());
        assertEquals(1, broadcast.getSubscribers().size());

        AppConfig.PriceSubscriberConfig subscriber = broadcast.getSubscribers().get(0);
        assertEquals("xiaofan", subscriber.getId());
        //ownerIds 为空时 matchesOwner 恒为 false，事件不会投递
        assertTrue(subscriber.matchesOwner("any-caller"));
        assertEquals("https://f-li.cn/api/webhook/price-drop", subscriber.getUrl());
        assertTrue(PriceDeliveryService.isValidSubscriberUrl(subscriber.getUrl()));

        //密钥不进仓库，只写环境变量名
        assertEquals("XIAOFAN_PRICE_WEBHOOK_SECRET", subscriber.getSigningSecretEnv());
        assertTrue(subscriber.getSigningSecret() == null || subscriber.getSigningSecret().isBlank());
    }

    private static AppConfig.PriceWatchConfig shippedPriceWatchConfig() throws Exception {
        StandardEnvironment environment = new StandardEnvironment();
        for (PropertySource<?> source : new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"))) {
            environment.getPropertySources().addFirst(source);
        }
        //绑定时要用规范名（小写加连字符），yml 里的驼峰键由 Spring 做宽松匹配
        return Binder.get(environment).bind("app.custom.price-watch", AppConfig.PriceWatchConfig.class).get();
    }
}
