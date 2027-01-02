package com.kellen.exception;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.connector.ClientAbortException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.ModelAndView;

/**
 * 响应已经开始输出以后才出错的，由这里收尾。
 *
 * <p>这时状态码与前一段内容已经发出去，写不了错误报文，也不能当成处理完了，所以排在 Spring 自己那一组处理器（顺序是 0）前面。
 * 交给它们的话，{@link ApiExceptionHandler} 会在后面再接一份报文，Spring 自带的那个会照常收尾；结果转成 JSON 转到一半失败的，
 * Jackson 已经把括号补齐，调用方收到的是一份少了几项、却合法的 JSON。</p>
 */
@Component
@Order(-1)
public class CommittedResponseExceptionResolver implements HandlerExceptionResolver {

    private static final Logger log = LoggerFactory.getLogger(CommittedResponseExceptionResolver.class);

    /**
     * 对方自己断开了的，没有要做的，只记 DEBUG；别的抛给容器，由它记成错误、断开连接，调用方看得出没收全。
     *
     * @return 响应还没开始输出时是 {@code null}，照旧交给后面的处理器；对方断开了的是空的，表示处理完了。
     * @throws IllegalStateException 响应写到一半失败，原因里是原来的异常。
     */
    @Override
    public ModelAndView resolveException(HttpServletRequest request, HttpServletResponse response, Object handler,
                                         Exception exception) {
        if (!response.isCommitted()) {
            return null;
        }
        if (clientLeft(exception)) {
            log.debug("响应没写完，对方已经断开: {}", exception.getMessage());
            return new ModelAndView();
        }
        if (request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE) != null) {
            return new ModelAndView(); // 容器已经记过这个错误，正往后面接错误页；接不上不用再报一次。
        }
        throw new IllegalStateException("响应写到一半失败", exception);
    }

    /**
     * 只认写响应失败的：控制器方法里的，Spring 包成前一种；静态文件的，是 Tomcat 自己的后一种。
     * 不按报错的文字认：上游的连接断开，文字一样，对方却还在等。
     */
    private static boolean clientLeft(Exception exception) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof AsyncRequestNotUsableException || cause instanceof ClientAbortException) {
                return true;
            }
        }
        return false;
    }
}
