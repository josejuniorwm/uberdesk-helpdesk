package com.uberdesk.helpdesk.service;

import com.uberdesk.helpdesk.Chamado;
import jakarta.mail.*;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.search.FlagTerm;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.Properties;

/**
 * @Service: Registra esta classe como um serviço gerenciado pelo Spring.
 * Responsabilidade:
 * 1. Conectar periodicamente na caixa de entrada via IMAP (porta 993 SSL).
 * 2. Ler os e-mails não lidos e repassá-los ao ChamadoService para abrir chamados no MySQL.
 * 3. Enviar uma resposta automática via SMTP confirmando o número do protocolo gerado.
 */
@Service
public class EmailTicketService {

    // Logger profissional do Spring/SLF4J (melhor que System.out.println para acompanhar nos logs do Docker)
    private static final Logger log = LoggerFactory.getLogger(EmailTicketService.class);

    // Credenciais do IMAP injetadas do application.properties (que puxam das variáveis de ambiente)
    @Value("${uberdesk.mail.imap.host}")
    private String host;

    @Value("${uberdesk.mail.imap.port}")
    private String port;

    @Value("${uberdesk.mail.imap.username}")
    private String username;

    @Value("${uberdesk.mail.imap.password}")
    private String password;

    // Serviço responsável pelas regras de negócio e persistência dos chamados no banco
    private final ChamadoService chamadoService;

    // Componente do Spring Boot responsável pelo envio de e-mails via SMTP
    private final JavaMailSender mailSender;

    // Construtor: o Spring injeta automaticamente o ChamadoService e o JavaMailSender
    public EmailTicketService(ChamadoService chamadoService, JavaMailSender mailSender) {
        this.chamadoService = chamadoService;
        this.mailSender = mailSender;
    }

    /**
     * 1. AGENDADOR DE LEITURA DA CAIXA DE ENTRADA (IMAP)
     * @Scheduled(fixedDelay = 60000): Executa automaticamente a cada 60 segundos (60.000 ms).
     * Usamos fixedDelay para garantir que o cronômetro só recomeça DEPOIS que a leitura anterior
     * terminar, evitando conexões simultâneas na mesma caixa de entrada.
     */
    @Scheduled(fixedDelay = 60000)
    public void checkInbox() {
        // Propriedades da conexão segura IMAP com SSL (IMAPS - porta 993)
        Properties props = new Properties();
        props.put("mail.store.protocol", "imaps");
        props.put("mail.imaps.host", host);
        props.put("mail.imaps.port", port);
        props.put("mail.imaps.ssl.enable", "true");
        // Timeouts de 10 segundos para não travar a aplicação caso o servidor de e-mail demore a responder
        props.put("mail.imaps.connectiontimeout", "10000");
        props.put("mail.imaps.timeout", "10000");

        try {
            Session session = Session.getInstance(props);

            // try-with-resources: fecha automaticamente a conexão (Store) ao final do bloco
            try (Store store = session.getStore("imaps")) {
                store.connect(host, username, password);

                // Abre a pasta principal "INBOX"
                try (Folder inbox = store.getFolder("INBOX")) {
                    // READ_WRITE é obrigatório para conseguir marcar os e-mails como LIDOS depois de processar
                    inbox.open(Folder.READ_WRITE);

                    // Filtra no servidor apenas as mensagens que ainda NÃO têm a flag SEEN (não lidas)
                    Message[] unreadMessages = inbox.search(new FlagTerm(new Flags(Flags.Flag.SEEN), false));

                    // Se não houver e-mails novos, encerra silenciosamente até o próximo ciclo
                    if (unreadMessages.length == 0) {
                        return;
                    }

                    log.info("Encontrados {} e-mail(s) não lido(s) na caixa de entrada.", unreadMessages.length);

                    // Processa cada e-mail não lido individualmente
                    for (Message message : unreadMessages) {
                        processMessage(message);
                    }
                }
            }
        } catch (Exception e) {
            log.error("Erro ao conectar ou verificar a caixa de entrada IMAP: {}", e.getMessage(), e);
        }
    }

    /**
     * 2. PROCESSAMENTO INDIVIDUAL DE CADA E-MAIL
     * Extrai os dados, evita loops infinitos, salva o chamado no banco, marca como lido e responde ao cliente.
     */
    private void processMessage(Message message) {
        try {
            // Extrai o endereço de e-mail puro do remetente (ex: "cliente@gmail.com")
            String remetente = ((InternetAddress) message.getFrom()[0]).getAddress();

            // TRAVA ANTI-LOOP: Se o e-mail foi enviado pela própria conta do sistema, ignora e marca como lido
            if (remetente.equalsIgnoreCase(username)) {
                log.warn("E-mail ignorado por ser do próprio remetente do sistema ({}).", remetente);
                message.setFlag(Flags.Flag.SEEN, true);
                return;
            }

            // Garante que o título nunca seja nulo ou vazio caso o cliente envie sem assunto
            String assunto = (message.getSubject() != null && !message.getSubject().isBlank())
                    ? message.getSubject()
                    : "(Sem assunto)";

            // Extrai o texto limpo do corpo do e-mail (suportando texto puro, Multipart e HTML)
            String corpo = extractText(message);

            log.info("Processando novo chamado via e-mail | De: [{}] | Assunto: {}", remetente, assunto);

            // Salva o chamado no MySQL e recupera o objeto salvo já com o ID (protocolo) gerado
            Chamado chamadoCriado = chamadoService.criarChamadoPorEmail(remetente, assunto, corpo);

            // Marca o e-mail como LIDO imediatamente após salvar no banco.
            // Se der erro ao salvar no banco, essa linha não roda e o e-mail tenta novamente no próximo minuto.
            message.setFlag(Flags.Flag.SEEN, true);
            log.info("Chamado #{} criado com sucesso e e-mail marcado como lido.", chamadoCriado.getId());

            // Dispara a resposta automática de confirmação para o cliente
            enviarConfirmacaoAbertura(remetente, chamadoCriado);

        } catch (Exception e) {
            log.error("Erro ao processar e-mail individual: {}", e.getMessage(), e);
        }
    }

    /**
     * 3. ENVIO DE RESPOSTA AUTOMÁTICA (SMTP)
     * Fica em um try-catch isolado: se o servidor SMTP falhar momentaneamente,
     * o chamado já foi salvo e marcado como lido, evitando duplicação no próximo ciclo.
     */
    private void enviarConfirmacaoAbertura(String destinatario, Chamado chamado) {
        try {
            SimpleMailMessage resposta = new SimpleMailMessage();
            resposta.setFrom(username);
            resposta.setTo(destinatario);
            resposta.setSubject("Re: [Chamado #" + chamado.getId() + "] " + chamado.getTitulo());
            resposta.setText(
                    "Olá!\n\n" +
                            "Recebemos a sua solicitação e abrimos o chamado #" + chamado.getId() + " no UberDesk.\n" +
                            "Assunto: " + chamado.getTitulo() + "\n\n" +
                            "Nossa equipe técnica já foi notificada e retornará em breve.\n\n" +
                            "Atenciosamente,\n" +
                            "Equipe UberDesk"
            );

            mailSender.send(resposta);
            log.info("E-mail de confirmação enviado para [{}] (Chamado #{}).", destinatario, chamado.getId());

        } catch (Exception e) {
            log.error("Chamado #{} foi criado, mas falhou ao enviar e-mail de confirmação para [{}]: {}",
                    chamado.getId(), destinatario, e.getMessage());
        }
    }

    /**
     * 4. EXTRATOR DE TEXTO DO CORPO DO E-MAIL
     * Percorre e-mails simples ou Multipart (texto + HTML + anexos) de forma recursiva
     * para extrair apenas o conteúdo legível.
     */
    private String extractText(Part part) throws Exception {
        // Caso 1: O e-mail já é texto puro simples
        if (part.isMimeType("text/plain")) {
            return part.getContent().toString().trim();
        }

        // Caso 2: O e-mail é composto por várias partes (Multipart)
        if (part.isMimeType("multipart/*")) {
            Multipart multipart = (Multipart) part.getContent();
            StringBuilder result = new StringBuilder();

            for (int i = 0; i < multipart.getCount(); i++) {
                BodyPart bodyPart = multipart.getBodyPart(i);

                // Dá preferência à versão em texto puro, que é mais limpa para salvar nas observações
                if (bodyPart.isMimeType("text/plain")) {
                    return bodyPart.getContent().toString().trim();
                } else if (bodyPart.isMimeType("multipart/*")) {
                    // Recursão para sub-partes aninhadas
                    result.append(extractText(bodyPart));
                }
            }

            if (!result.isEmpty()) {
                return result.toString().trim();
            }
        }

        // Caso 3 (Fallback): O e-mail só tem versão HTML -> remove as tags HTML básicas
        if (part.isMimeType("text/html")) {
            return part.getContent().toString()
                    .replaceAll("<[^>]*>", "")
                    .trim();
        }

        return "(Corpo do e-mail vazio ou em formato não suportado)";
    }
}