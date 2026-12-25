package com.chx.saleswithagent;

import com.chx.saleswithagent.Agent.PythonAgentReply;
import com.chx.saleswithagent.Agent.PythonAgentStream;
import com.chx.saleswithagent.Controller.SupportController;
import com.chx.saleswithagent.DTO.MessageRequest;
import com.chx.saleswithagent.Repository.SupportRepository;
import com.chx.saleswithagent.Service.Impl.SupportServiceImpl;
import com.chx.saleswithagent.VO.MessageVO;
import com.chx.saleswithagent.VO.SendMessageVO;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.*;

class SupportRetryTest {
    @Test
    void repeatedSyncAndStreamRequestsUseTheOriginalTurn() {
        var repo = mock(SupportRepository.class);
        var agent = mock(PythonAgentReply.class);
        var stream = mock(PythonAgentStream.class);
        var service = new SupportServiceImpl();
        ReflectionTestUtils.setField(service, "supportRepository", repo);
        ReflectionTestUtils.setField(service, "pythonAgentReply", agent);
        ReflectionTestUtils.setField(service, "pythonAgentStream", stream);
        var controller = new SupportController();
        ReflectionTestUtils.setField(controller, "supportService", service);

        var user = new MessageVO();
        user.setId(13);
        var reply = new MessageVO();
        reply.setId(21);
        var request = new MessageRequest();
        request.setContent("查看订单");
        request.setClientMessageId("m-123");
        when(repo.beginTurn(7, "查看订单", "m-123"))
                .thenReturn(new SupportRepository.Turn(user, null, false))
                .thenReturn(new SupportRepository.Turn(user, reply, false));

        var pending = (SendMessageVO) controller.sendMessage(7, request, null).getData();
        assertSame(user, pending.getUserMessage());
        assertEquals("AWAITING_REPLY", pending.getStatus());
        var saved = (SendMessageVO) controller.sendMessage(7, request, null).getData();
        assertSame(reply, saved.getReply());
        request.setClientMessageId(null);
        controller.sendMessageStream(7, request, "m-123");
        verify(stream).replay(user, reply);
        verifyNoMoreInteractions(stream);
        verifyNoInteractions(agent);
    }
}
