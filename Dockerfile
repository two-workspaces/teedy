# Teedy from its official image, pinned to a release, with what Railway needs around it.
# Before bumping the tag: read the release notes, compare the classes below with the new
# version (the checksums stop the build when one changed), and check whether upstream has
# fixed CVE-2026-142322 itself.
FROM sismics/docs:v1.12 AS build

ADD --checksum=sha256:5205385038937b1afec4ee0aae3653c68f2433c77294d5a12d59650af1282183 \
	https://raw.githubusercontent.com/sismics/docs/v1.12/docs-web/src/main/java/com/sismics/docs/rest/resource/BaseResource.java /src/
ADD --checksum=sha256:e027167d93d0c96d9eb69a8f24923ffcef5beffa85bed16caaabf292efbd0e4c \
	https://raw.githubusercontent.com/sismics/docs/v1.12/docs-core/src/main/java/com/sismics/docs/core/listener/async/FileProcessingAsyncListener.java /src/
ADD --checksum=sha256:9372408203cf84130be9bc831a5b7cd57dde974431c5414dd9ddaaa659e2d650 \
	https://raw.githubusercontent.com/sismics/docs/v1.12/docs-core/src/main/java/com/sismics/docs/core/util/FileUtil.java /src/
ADD --checksum=sha256:c2236ef208772edd9e669737d00c1151fcb2d14b30a35c84cf0f55e9c919a858 \
	https://raw.githubusercontent.com/sismics/docs/v1.12/docs-core/src/main/java/com/sismics/docs/core/util/format/ImageFormatHandler.java /src/
COPY railway/Front.java railway/Boot.java railway/Ocr.java /src/

# 1. BaseResource: ?share= is taken for a share only when such a share exists. In 1.12 the value
#    is used as is, so share=admin opens any document without signing in (CVE-2026-142322).
# 2. FileProcessingAsyncListener, FileUtil and ImageFormatHandler: text recognition of one file at a time on small
#    services, with a quarter of the memory per page, and without a 10-second file write per page.
# 3. web.xml: railway.Front is declared last, so it starts after Teedy's own filters, and mapped
#    first, so every request passes it first.
RUN set -eux; \
	mkdir /teedy; cd /teedy; unzip -q /app/webapps/docs.war; \
	sed -i 's/if (shareId != null) {/if (shareId != null \&\& railway.Front.isShare(shareId)) {/' /src/BaseResource.java; \
	test "$(grep -c 'railway.Front.isShare(shareId)' /src/BaseResource.java)" = 1; \
	sed -i 's/String content = extractContent(event, user.get(), file.get());/String content = railway.Ocr.inTurn(() -> extractContent(event, user.get(), file.get()));/' /src/FileProcessingAsyncListener.java; \
	test "$(grep -c railway.Ocr.inTurn /src/FileProcessingAsyncListener.java)" = 1; \
	sed -i '/Upscale, grayscale and deskew the image/,/resizedImage.flush();/c\        BufferedImage deskewedImage = railway.Ocr.prepare(image);' /src/FileUtil.java; \
	test "$(grep -cE 'railway.Ocr.prepare|Scalr[.]|new ImageDeskew' /src/FileUtil.java)" = 1; \
	sed -i 's/ImageIO.write(deskewedImage, "tiff", tmpFile.toFile());/railway.Ocr.write(deskewedImage, tmpFile);/' /src/FileUtil.java; \
	test "$(grep -cE 'railway.Ocr.write|"tiff"' /src/FileUtil.java)" = 1; \
	sed -i 's/ImageIO.read(inputStream)/railway.Ocr.read(inputStream)/' /src/ImageFormatHandler.java; \
	test "$(grep -c 'railway.Ocr.read(inputStream)' /src/ImageFormatHandler.java)" = 2; \
	javac -proc:none -d WEB-INF/classes \
		-cp "$(ls /opt/jetty/lib/jakarta.servlet-api-6.1.*.jar):WEB-INF/classes:WEB-INF/lib/*" /src/*.java; \
	f=WEB-INF/web.xml; \
	filter='<filter><filter-name>railway</filter-name><filter-class>railway.Front</filter-class><async-supported>true</async-supported></filter>'; \
	mapping='<filter-mapping><filter-name>railway</filter-name><url-pattern>/api/*</url-pattern></filter-mapping>'; \
	first=$(grep -n '<filter-mapping>' $f | head -1 | cut -d: -f1); \
	last=$(grep -n '</filter>' $f | tail -1 | cut -d: -f1); \
	test "$first" -lt "$last"; \
	sed -i -e "${last}a $filter" -e "${first}i $mapping" $f; \
	test "$(grep -c railway $f)" = 2; \
	chmod -R a+rX /teedy

FROM sismics/docs:v1.12
COPY --from=build /teedy /app/teedy
COPY railway/teedy.xml /app/webapps/docs.xml
COPY --chmod=0755 railway-entrypoint.sh /usr/local/bin/
RUN rm /app/webapps/docs.war
CMD ["railway-entrypoint.sh"]
