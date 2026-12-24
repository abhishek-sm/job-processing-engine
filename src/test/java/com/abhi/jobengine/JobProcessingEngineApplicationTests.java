package com.abhi.jobengine;

import com.abhi.jobengine.domain.JobType;
import com.abhi.jobengine.executor.JobExecutorRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class JobProcessingEngineApplicationTests {

	@Autowired
	private JobExecutorRegistry jobExecutorRegistry;

	@Test
	void contextLoads() {
	}

	@Test
	void everyJobTypeHasAnExecutor() {
		assertThat(jobExecutorRegistry.supportedJobTypes()).containsExactlyInAnyOrder(JobType.values());
	}

}
