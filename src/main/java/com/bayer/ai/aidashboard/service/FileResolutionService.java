package com.bayer.ai.aidashboard.service;

import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
@RequiredArgsConstructor
public class FileResolutionService {

    private final ChatClient chatClient;

    public String resolveFile(
            String userPrompt,
            List<String> availableFiles) {

        String fileList =
                String.join("\n", availableFiles);

        String prompt = """
                Available files:

                %s

                User Request:
                %s

                Return ONLY the best matching filename.

                If no file matches return:
                NONE
                """
                .formatted(fileList, userPrompt);

        return chatClient.prompt()
                .user(prompt)
                .call()
                .content()
                .trim();
    }
}