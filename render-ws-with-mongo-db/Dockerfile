# ======================================================================================
# Builds an all-inclusive fat Docker image that contains:
#
# 1. the tools needed to build render web services and clients
# 2. the render source code and dependent libraries
# 3. a Jetty web server with render web services and neuroglancer deployed
# 4. a MongoDB server
#
# The steps in this Dockerfile should match the basic installation steps listed at:
#   https://github.com/saalfeldlab/render/blob/master/docs/src/site/markdown/render-ws.md
#
# To build with CORS enabled only for https://neuroglancer-demo.appspot.com (the default build):
#   cd ${RENDER_REPO_ROOT_DIR}
#   docker build --file render-ws-with-mongo-db/Dockerfile --no-cache --build-arg CORS_ALLOWED_ORIGINS='https://neuroglancer-demo.appspot.com' --tag ghcr.io/janeliascicomp/render-ws-with-mongodb:1.0.9 .
#
# To build with CORS enabled for all origins (note tag suffix '.cors-star'):
#   cd ${RENDER_REPO_ROOT_DIR}
#   docker build --file render-ws-with-mongo-db/Dockerfile --no-cache --build-arg CORS_ALLOWED_ORIGINS='*' --tag ghcr.io/janeliascicomp/render-ws-with-mongodb:1.0.9.cors-star .
#
# To run a container in detached mode:
#   docker run --publish 8080:8080 --detach --rm ghcr.io/janeliascicomp/render-ws-with-mongodb:1.0.9
#
# To run a container in detached mode with the standard MongoDB dump directory mounted:
#   docker run --publish 8080:8080 --detach --rm --mount type=bind,source=/mnt/disks/mongodb_dump_fs/dump,target=/mnt/disks/mongodb_dump_fs/dump ghcr.io/janeliascicomp/render-ws-with-mongodb:1.0.9
#
# To run a container with 4GB headroom and the test/two_z_with_four_tiles/mongodb/render collections loaded at startup:
#   docker run --publish 8080:8080 --detach --rm ghcr.io/janeliascicomp/render-ws-with-mongodb:1.0.9 4 test/two_z_with_four_tiles/mongodb/render
#
# To launch an interactive bash shell within a new container:
#   docker run --interactive --tty --publish 8080:8080 --entrypoint /bin/bash --rm ghcr.io/janeliascicomp/render-ws-with-mongodb:1.0.9
#
# To launch an interactive bash shell within an already running container:
#   docker ps -a     # to get the container id
#   docker exec --interactive --tty <container-id> /bin/bash
#
# To launch an interactive bash shell within an already running container when only one container is running:
#   docker exec --interactive --tty "$(docker ps -q)" /bin/bash
#
# To push the image to the janeliascicomp containers GitHub registry (see https://github.com/JaneliaSciComp/containers/tree/main):
#   docker push ghcr.io/janeliascicomp/render-ws-with-mongodb:1.0.9
#
# Published Containers Notes:
#   - Before pushing, your docker instance needs to be logged in to GitHub.
#     For details on how to do that from docker see:
#     https://github.com/JaneliaSciComp/containers/tree/main?tab=readme-ov-file#publishing-images
#
#   - The list of successfully published render-ws-with-mongodb containers can be found at:
#     https://github.com/JaneliaSciComp/containers/pkgs/container/render-ws-with-mongodb
# ======================================================================================

FROM ubuntu:22.04
LABEL maintainer="Eric Trautman <trautmane@janelia.hhmi.org>"

# 1: Install Git, Maven, curl, vim, jq
RUN apt-get update && \
    apt-get -y upgrade && \
    apt-get install -y git maven curl vim jq

# 2. Clone the Repository
WORKDIR /var/www/
RUN git clone https://github.com/saalfeldlab/render.git

# 3. Install JDK and Jetty
WORKDIR /var/www/render/

# Uncomment next line to switch to different source branch
RUN git checkout newsolver

RUN ./render-ws/src/main/scripts/install.sh && \
    cp ./render-ws-with-mongo-db/*.sh . && \
    chmod 755 *.sh && \
    cp -r ./render-ws-with-mongo-db/other . && \
    chmod 755 other/*.sh && \
    cp -r ./render-ws-with-mongo-db/test . && \
    mkdir -p /var/www/render/test/two-z-with-four-tiles/images && \
    cp ./render-app/src/test/resources/stitch-test/col007?_row002?_cam?.png /var/www/render/test/two-z-with-four-tiles/images

# Optional: uncomment allowedOrigins in web.xml to enable CORS for the specified origins.
# Pass --build-arg CORS_ALLOWED_ORIGINS='*' (or a specific origin) to enable.
ARG CORS_ALLOWED_ORIGINS=""
RUN if [ -n "${CORS_ALLOWED_ORIGINS}" ]; then \
      sed -i \
        -e '/REMOVE LINE TO ALLOW CROSS ORIGIN REQUESTS/d' \
        -e "s|<param-value>\*</param-value>|<param-value>${CORS_ALLOWED_ORIGINS}</param-value>|" \
        ./render-ws/src/main/webapp/WEB-INF/web.xml; \
    fi

# 4. Build only the render-app and render-ws modules and skip tests, then
# 5. Deploy Web Service and remove all unneeded source and build artifacts
#    leaving only render/deploy and render/startup_mongodb_and_jetty.sh
#
#    The build and the removal must be in the same RUN.  Files removed by a later RUN are only hidden,
#    they stay in the earlier layer and so in the image, where vulnerability scanners find them.  This
#    matters for /root/.m2, which holds every library and maven plugin dependency downloaded by the build
#    (e.g. an old log4j-core pulled in by a plugin, since pom-scijava's managed versions only apply to
#    project dependencies), and for the exploded render-ws/target webapp directory.
#
#    The neuroglancer build is deployed as its own webapp next to render-ws.war so that it is served
#    from http://<host>:8080/ng/ .  Serving it from the same origin as http://<host>:8080/render-ws/v1/
#    avoids the CORS and mixed content restrictions that block a neuroglancer hosted elsewhere from
#    reading render data over plain http.
#
#    NOTE: the ng copy must happen before the rm -rf below removes the render-ws-with-mongo-db directory.
RUN { echo 'JAVA_HOME="$(readlink -m ./deploy/*jdk*)"'; } >> ~/.mavenrc  && \
    mvn --version && \
    mvn --batch-mode --projects ".,render-app,render-ws" -Dproject.build.sourceEncoding=UTF-8 -Dmaven.test.skip package && \
    cp render-ws/target/render-ws-*.war deploy/jetty_base/webapps/render-ws.war && \
    cp -r ./render-ws-with-mongo-db/ng deploy/jetty_base/webapps/ng && \
    rm -rf .[dgi]* Dockerfile LICENSE README.md docker-build-and-push.sh docs examples pom.xml \
    render-app render-ws render-ws-java-client render-ws-spark-client render-ws-with-mongo-db trakem2-scripts \
    /tmp/extract* /root/.m2

# 6. Install MongoDB 6.0.4

# needed for access to https mongodb resources
RUN apt-get -y install apt-transport-https gnupg wget sudo

# this line is not in the MongoDB steps, but is needed to skip interactive tzdata prompt ( see https://stackoverflow.com/a/44333806 )
RUN DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends tzdata

# steps from https://www.mongodb.com/docs/v6.0/tutorial/install-mongodb-on-ubuntu/#install-mongodb-community-edition
# with all packages except mongodb-org-server and mongodb-org-tools removed
RUN wget -qO - https://www.mongodb.org/static/pgp/server-6.0.asc | sudo apt-key add - && \
    sudo ln -s /bin/true /bin/systemctl && \
    echo "deb [ arch=amd64,arm64 ] https://repo.mongodb.org/apt/ubuntu jammy/mongodb-org/6.0 multiverse" | sudo tee /etc/apt/sources.list.d/mongodb-org-6.0.list && \
    sudo apt-get update && \
    sudo apt-get install -y mongodb-org-server=6.0.4 mongodb-org-tools=6.0.4 mongodb-mongosh=2.3.8 && \
    echo "mongodb-org-server hold" | sudo dpkg --set-selections && \
    echo "mongodb-org-tools hold" | sudo dpkg --set-selections && \
    echo "mongodb-mongosh hold" | sudo dpkg --set-selections && \
    sudo rm /bin/systemctl

# expose the render port
EXPOSE 8080

# Use ENTRYPOINT so that optional arguments passed to `docker run` are forwarded
# to startup_mongodb_and_jetty.sh as positional parameters:
#   $1  HEADROOM_MEM_GB  (default: 8)
#   $2  TEST_DATA_DIR    (optional mongodump directory; triggers mongorestore before Jetty starts)
ENTRYPOINT ["./startup_mongodb_and_jetty.sh"]