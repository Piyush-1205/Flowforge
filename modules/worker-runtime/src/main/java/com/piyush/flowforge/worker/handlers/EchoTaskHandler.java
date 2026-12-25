package com.piyush.flowforge.worker.handlers;

import com.piyush.flowforge.taskspi.TaskContext;
import com.piyush.flowforge.taskspi.TaskHandler;
import org.springframework.stereotype.Component;

import java.util.Map;

/** Returns the workflow input unchanged. Useful for wiring and smoke-testing workflows. */
@Component
public class EchoTaskHandler implements TaskHandler {

	@Override
	public String handlerType() {
		return "echo";
	}

	@Override
	public Map<String, Object> execute(TaskContext context) {
		return context.workflowInput();
	}
}
