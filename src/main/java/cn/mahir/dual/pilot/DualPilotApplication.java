package cn.mahir.dual.pilot;

import cn.mahir.dual.pilot.rag.modules.KnowEngineQueryTransformer;
import org.springframework.beans.BeansException;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;

@SpringBootApplication
public class DualPilotApplication implements ApplicationContextAware{

    public static void main(String[] args) {
        SpringApplication.run(DualPilotApplication.class, args);
    }

    @Override
    public void setApplicationContext(ApplicationContext applicationContext) throws BeansException {
        KnowEngineQueryTransformer.setApplicationContext(applicationContext);
    }
}
